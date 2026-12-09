/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.r2dbc.proxy.observation;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import brave.Tracing;
import brave.handler.MutableSpan;
import brave.propagation.ThreadLocalCurrentTraceContext;
import brave.sampler.Sampler;
import brave.test.TestSpanHandler;
import io.micrometer.tracing.brave.bridge.BraveBaggageManager;
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext;
import io.micrometer.tracing.brave.bridge.BravePropagator;
import io.micrometer.tracing.brave.bridge.BraveTracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.handler.PropagatingSenderTracingObservationHandler;
import io.micrometer.tracing.handler.TracingObservationHandler;
import io.r2dbc.proxy.ProxyConnectionFactory;
import io.r2dbc.spi.Batch;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.Result;
import io.r2dbc.spi.Statement;
import io.r2dbc.spi.test.MockResult;
import io.r2dbc.spi.test.MockRow;
import io.r2dbc.spi.test.MockRowMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verify {@link ObservationProxyExecutionListener} creates one span per subscription when the publishers
 * returned by proxied objects ({@code ConnectionFactory#create}, {@code Statement#execute},
 * {@code Batch#execute}) are subscribed multiple times (e.g. retry, repeat, r2dbc-pool).
 *
 * @author Tadaya Tsuyukubo
 */
class ObservationProxyExecutionListenerResubscriptionTest {

    private static final AtomicInteger DB_COUNTER = new AtomicInteger();

    private TestSpanHandler spans;

    private Tracing tracing;

    private ObservationRegistry registry;

    private LifecycleRecorder lifecycle;

    private ConnectionFactory h2;

    private ConnectionFactory proxyH2;

    @BeforeEach
    void setUp() {
        this.spans = new TestSpanHandler();
        this.tracing = Tracing.newBuilder()
            .currentTraceContext(ThreadLocalCurrentTraceContext.create())
            .sampler(Sampler.ALWAYS_SAMPLE)
            .addSpanHandler(this.spans)
            .build();
        BraveTracer tracer = new BraveTracer(this.tracing.tracer(),
            new BraveCurrentTraceContext(this.tracing.currentTraceContext()), new BraveBaggageManager());
        this.lifecycle = new LifecycleRecorder();
        this.registry = ObservationRegistry.create();
        List<TracingObservationHandler<?>> handlers = new ArrayList<>();
        handlers.add(new PropagatingSenderTracingObservationHandler<QueryContext>(tracer, new BravePropagator(this.tracing)));
        handlers.add(new DefaultTracingObservationHandler(tracer));
        this.registry.observationConfig()
            .observationHandler(new ObservationHandler.FirstMatchingCompositeObservationHandler(handlers))
            .observationHandler(this.lifecycle);

        // separate in-memory database per test
        String url = "r2dbc:h2:mem:///observation-resubscription-" + DB_COUNTER.incrementAndGet() + "?options=DB_CLOSE_DELAY=-1";
        this.h2 = ConnectionFactories.get(url);
        ObservationProxyExecutionListener listener = new ObservationProxyExecutionListener(this.registry, this.h2, url);
        listener.setIncludeParameterValues(true);
        this.proxyH2 = ProxyConnectionFactory.builder(this.h2).listener(listener).build();

        executeOnRawConnection("CREATE TABLE emp(id INT, name VARCHAR(20))");
        executeOnRawConnection("INSERT INTO emp VALUES (10, 'Foo'), (20, 'Bar'), (30, 'Baz')");
    }

    @AfterEach
    void tearDown() {
        executeOnRawConnection("SHUTDOWN");
        this.tracing.close();
    }

    @Test
    void statementExecuteWithRetry() {
        // first subscription fails because the table does not exist, it is created before the retry
        AtomicBoolean created = new AtomicBoolean();
        Observation parent = Observation.start("parent", this.registry);

        Flux<String> flux = Flux.usingWhen(this.proxyH2.create(),
            connection -> Flux.from(connection.createStatement("SELECT name FROM dept WHERE id = $1").bind(0, 1).execute())
                .doOnError(ex -> {
                    if (created.compareAndSet(false, true)) {
                        executeOnRawConnection("CREATE TABLE dept(id INT, name VARCHAR(20))");
                        executeOnRawConnection("INSERT INTO dept VALUES (1, 'Sales')");
                    }
                })
                .retry(1)
                .flatMap(result -> result.map((row, metadata) -> row.get("name", String.class))),
            Connection::close);

        StepVerifier.create(withParent(flux, parent))
            .expectNext("Sales")
            .verifyComplete();
        parent.stop();

        List<MutableSpan> querySpans = querySpans();
        assertThat(querySpans).hasSize(2);

        MutableSpan failed = querySpans.get(0);
        MutableSpan succeeded = querySpans.get(1);
        assertThat(failed.error()).isNotNull();
        assertThat(succeeded.error()).isNull();
        assertThat(failed.id()).isNotEqualTo(succeeded.id());
        for (MutableSpan span : querySpans) {
            assertThat(span.tags())
                .containsEntry("r2dbc.query[0]", "SELECT name FROM dept WHERE id = $1")
                .containsEntry("r2dbc.params[0]", "(1)");
        }
        assertThat(succeeded.annotations()).hasSize(1);

        assertChildrenOf(querySpans, "parent");
        this.lifecycle.assertBalanced(2);
    }

    @Test
    void statementExecuteWithRetryExhausted() {
        Observation parent = Observation.start("parent", this.registry);

        Flux<Result> flux = Flux.usingWhen(this.proxyH2.create(),
            connection -> Flux.from(connection.createStatement("SELECT name FROM no_such_table").execute())
                .retry(2),
            Connection::close);

        StepVerifier.create(withParent(flux, parent))
            .verifyError();
        parent.stop();

        List<MutableSpan> querySpans = querySpans();
        assertThat(querySpans).hasSize(3);
        assertThat(querySpans).allSatisfy(span -> assertThat(span.error()).isNotNull());
        assertThat(querySpans).extracting(MutableSpan::id).doesNotHaveDuplicates();

        assertChildrenOf(querySpans, "parent");
        this.lifecycle.assertBalanced(3);
    }

    @Test
    void statementExecuteWithRepeat() {
        Observation parent = Observation.start("parent", this.registry);

        Flux<String> flux = Flux.usingWhen(this.proxyH2.create(),
            connection -> Flux.from(connection.createStatement("SELECT name FROM emp WHERE id = $1").bind(0, 20).execute())
                .repeat(2)
                .concatMap(result -> result.map((row, metadata) -> row.get("name", String.class))),
            Connection::close);

        StepVerifier.create(withParent(flux, parent))
            .expectNext("Bar", "Bar", "Bar")
            .verifyComplete();
        parent.stop();

        List<MutableSpan> querySpans = querySpans();
        assertThat(querySpans).hasSize(3);
        assertThat(querySpans).extracting(MutableSpan::id).doesNotHaveDuplicates();
        assertThat(querySpans).allSatisfy(span -> {
            assertThat(span.error()).isNull();
            assertThat(span.tags())
                .containsEntry("r2dbc.query[0]", "SELECT name FROM emp WHERE id = $1")
                .containsEntry("r2dbc.params[0]", "(20)");
            // one result per execution
            assertThat(span.annotations()).hasSize(1);
        });

        assertChildrenOf(querySpans, "parent");
        this.lifecycle.assertBalanced(3);
    }

    @Test
    void statementExecuteSubscribedByDifferentParents() {
        // the same "execute" publisher is subscribed with different parent observations
        Observation parent1 = Observation.start("parent-1", this.registry);
        Observation parent2 = Observation.start("parent-2", this.registry);

        Connection connection = Mono.from(this.proxyH2.create()).block();
        Flux<String> names = Flux.from(connection.createStatement("SELECT name FROM emp WHERE id = $1").bind(0, 30).execute())
            .flatMap(result -> result.map((row, metadata) -> row.get("name", String.class)));

        StepVerifier.create(withParent(names, parent1)).expectNext("Baz").verifyComplete();
        StepVerifier.create(withParent(names, parent2)).expectNext("Baz").verifyComplete();
        Mono.from(connection.close()).block();

        parent1.stop();
        parent2.stop();

        List<MutableSpan> querySpans = querySpans();
        assertThat(querySpans).hasSize(2);
        assertThat(querySpans.get(0).parentId()).isEqualTo(spanIdOf("parent-1"));
        assertThat(querySpans.get(1).parentId()).isEqualTo(spanIdOf("parent-2"));
        this.lifecycle.assertBalanced(2);
    }

    @Test
    void batchExecuteWithRepeat() {
        Observation parent = Observation.start("parent", this.registry);

        Flux<Long> flux = Flux.usingWhen(this.proxyH2.create(),
            connection -> {
                Batch batch = connection.createBatch()
                    .add("UPDATE emp SET name = 'Qux' WHERE id = 10")
                    .add("UPDATE emp SET name = 'Quux' WHERE id = 20");
                return Flux.from(batch.execute())
                    .repeat(1)
                    // r2dbc-h2 emits Integer for "getRowsUpdated", count the results instead of comparing values
                    .concatMap(Result::getRowsUpdated);
            },
            Connection::close);

        StepVerifier.create(withParent(flux, parent).count())
            .expectNext(4L)
            .verifyComplete();
        parent.stop();

        List<MutableSpan> querySpans = querySpans();
        assertThat(querySpans).hasSize(2);
        assertThat(querySpans).extracting(MutableSpan::id).doesNotHaveDuplicates();
        assertThat(querySpans).allSatisfy(span -> {
            assertThat(span.error()).isNull();
            assertThat(span.tags())
                .containsEntry("r2dbc.query[0]", "UPDATE emp SET name = 'Qux' WHERE id = 10")
                .containsEntry("r2dbc.query[1]", "UPDATE emp SET name = 'Quux' WHERE id = 20");
        });

        assertChildrenOf(querySpans, "parent");
        this.lifecycle.assertBalanced(2);
    }

    @Test
    void connectionFactoryCreateSubscribedMultipleTimes() {
        // like r2dbc-pool, subscribe the publisher from one "create" call multiple times.
        // hold all connections, then run a query on each with a different parent.
        Mono<Connection> create = Mono.from(this.proxyH2.create());
        List<Connection> connections = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            connections.add(create.block());
        }
        assertThat(connections).doesNotHaveDuplicates();

        List<Observation> parents = new ArrayList<>();
        for (int i = 0; i < connections.size(); i++) {
            Observation parent = Observation.start("parent-" + i, this.registry);
            parents.add(parent);
            Connection connection = connections.get(i);
            Flux<String> names = Flux.from(connection.createStatement("SELECT name FROM emp WHERE id = 10").execute())
                .flatMap(result -> result.map((row, metadata) -> row.get("name", String.class)));
            StepVerifier.create(withParent(names, parent)).expectNext("Foo").verifyComplete();
        }

        // closing one connection must not affect queries on the others
        Mono.from(connections.get(0).close()).block();
        Flux<String> names = Flux.from(connections.get(1).createStatement("SELECT name FROM emp WHERE id = 20").execute())
            .flatMap(result -> result.map((row, metadata) -> row.get("name", String.class)));
        StepVerifier.create(withParent(names, parents.get(1))).expectNext("Bar").verifyComplete();

        for (int i = 1; i < connections.size(); i++) {
            Mono.from(connections.get(i).close()).block();
        }
        parents.forEach(Observation::stop);

        List<MutableSpan> querySpans = querySpans();
        assertThat(querySpans).hasSize(4);
        assertThat(querySpans).allSatisfy(span -> assertThat(span.error()).isNull());
        assertThat(querySpans).extracting(MutableSpan::parentId)
            .containsExactly(spanIdOf("parent-0"), spanIdOf("parent-1"), spanIdOf("parent-2"), spanIdOf("parent-1"));
        this.lifecycle.assertBalanced(4);
    }

    @Test
    void statementExecuteSubscribedConcurrently() {
        // Two subscriptions to the same "execute" publisher are in flight at the same time, each with a different parent.
        // The driver is mocked to control when each execution completes.
        Sinks.Empty<Void> release = Sinks.empty();
        Statement statement = mock(Statement.class);
        doReturn(Flux.defer(() -> release.asMono().thenMany(Flux.just(createResult()))))
            .when(statement).execute();
        Connection connection = mock(Connection.class);
        when(connection.createStatement(anyString())).thenReturn(statement);
        ConnectionFactory connectionFactory = mock(ConnectionFactory.class);
        doReturn(Mono.just(connection)).when(connectionFactory).create();
        ConnectionFactoryMetadata metadata = mock(ConnectionFactoryMetadata.class);
        when(metadata.getName()).thenReturn("mock-db");
        when(connectionFactory.getMetadata()).thenReturn(metadata);

        ObservationProxyExecutionListener listener = new ObservationProxyExecutionListener(this.registry, connectionFactory, "r2dbc:mock://localhost:5432/db");
        ConnectionFactory proxyConnectionFactory = ProxyConnectionFactory.builder(connectionFactory).listener(listener).build();

        Observation parent1 = Observation.start("parent-1", this.registry);
        Observation parent2 = Observation.start("parent-2", this.registry);

        Connection proxyConnection = Mono.from(proxyConnectionFactory.create()).block();
        Publisher<? extends Result> execute = proxyConnection.createStatement("SELECT 1").execute();
        Flux<Object> rows = Flux.from(execute).flatMap(result -> result.map((row, metadata1) -> row));

        List<Object> received = Collections.synchronizedList(new ArrayList<>());
        withParent(rows, parent1).subscribe(received::add);
        withParent(rows, parent2).subscribe(received::add);

        // both are in flight
        assertThat(this.lifecycle.started()).isEqualTo(2);
        assertThat(this.lifecycle.stopped()).isEqualTo(0);

        release.tryEmitEmpty();
        assertThat(received).hasSize(2);

        parent1.stop();
        parent2.stop();

        List<MutableSpan> querySpans = querySpans();
        assertThat(querySpans).hasSize(2);
        assertThat(querySpans).extracting(MutableSpan::parentId)
            .containsExactlyInAnyOrder(spanIdOf("parent-1"), spanIdOf("parent-2"));
        assertThat(querySpans).allSatisfy(span -> {
            assertThat(span.error()).isNull();
            assertThat(span.annotations()).hasSize(1);
            assertThat(span.tags()).containsEntry("r2dbc.query[0]", "SELECT 1");
        });
        this.lifecycle.assertBalanced(2);
    }

    private static Result createResult() {
        return MockResult.builder().rowMetadata(MockRowMetadata.empty()).row(MockRow.empty()).build();
    }

    private <T> Flux<T> withParent(Flux<T> flux, Observation parent) {
        return flux.contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, parent));
    }

    private List<MutableSpan> querySpans() {
        return this.spans.spans().stream()
            .filter(span -> "query".equals(span.name()))
            .collect(Collectors.toList());
    }

    private String spanIdOf(String name) {
        List<MutableSpan> spans = this.spans.spans().stream()
            .filter(span -> name.equals(span.name()))
            .collect(Collectors.toList());
        assertThat(spans).as("span named %s", name).hasSize(1);
        return spans.get(0).id();
    }

    private void assertChildrenOf(List<MutableSpan> spans, String parentName) {
        String parentSpanId = spanIdOf(parentName);
        assertThat(spans).extracting(MutableSpan::parentId).containsOnly(parentSpanId);
    }

    private void executeOnRawConnection(String sql) {
        Flux.usingWhen(this.h2.create(),
                connection -> Flux.from(connection.createStatement(sql).execute()).flatMap(Result::getRowsUpdated),
                Connection::close)
            .blockLast(Duration.ofSeconds(10));
    }

    /**
     * Records start/stop of each query observation to detect an observation that is stopped twice or never stopped.
     */
    static class LifecycleRecorder implements ObservationHandler<QueryContext> {

        private final Map<QueryContext, Integer> starts = Collections.synchronizedMap(new IdentityHashMap<>());

        private final Map<QueryContext, Integer> stops = Collections.synchronizedMap(new IdentityHashMap<>());

        @Override
        public void onStart(QueryContext context) {
            this.starts.merge(context, 1, Integer::sum);
        }

        @Override
        public void onStop(QueryContext context) {
            this.stops.merge(context, 1, Integer::sum);
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof QueryContext;
        }

        int started() {
            return sum(this.starts);
        }

        int stopped() {
            return sum(this.stops);
        }

        private static int sum(Map<QueryContext, Integer> map) {
            synchronized (map) {
                return map.values().stream().mapToInt(Integer::intValue).sum();
            }
        }

        void assertBalanced(int expectedObservations) {
            assertThat(this.starts).as("started query observations").hasSize(expectedObservations);
            assertThat(this.starts.values()).as("each observation started once").containsOnly(1);
            assertThat(this.stops.keySet()).as("every started observation is stopped").isEqualTo(this.starts.keySet());
            assertThat(this.stops.values()).as("each observation stopped once").containsOnly(1);
        }
    }

}
