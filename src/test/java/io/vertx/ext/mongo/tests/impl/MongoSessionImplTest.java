package io.vertx.ext.mongo.tests.impl;

import com.mongodb.*;
import com.mongodb.connection.ClusterConnectionMode;
import com.mongodb.connection.ClusterDescription;
import com.mongodb.connection.ClusterType;
import com.mongodb.reactivestreams.client.ClientSession;
import io.vertx.core.*;
import io.vertx.core.Future;
import io.vertx.core.internal.CloseFuture;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.mongo.ClientSessionOptions;
import io.vertx.ext.mongo.MongoClient;
import io.vertx.ext.mongo.MongoSession;
import io.vertx.ext.mongo.TransactionOptions;
import io.vertx.ext.mongo.impl.MongoClientImpl;
import io.vertx.ext.mongo.impl.MongoSessionImpl;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.junit.Assert.*;

public class MongoSessionImplTest {

  private static final String UNKNOWN_COMMIT_RESULT = "UnknownTransactionCommitResult";
  private static final String TRANSIENT_TRANSACTION_ERROR = "TransientTransactionError";
  private static final int MANY_RETRIES = 20_000;

  private Vertx vertx;
  private ContextInternal context;
  private FakeDriverSession driver;
  private MongoSessionImpl session;

  @Before
  public void before() {
    vertx = Vertx.vertx();
    context = (ContextInternal) vertx.getOrCreateContext();
    driver = new FakeDriverSession();
    session = new MongoSessionImpl(context, fakeClient(), driver.proxy(), null);
  }

  @After
  public void after() throws Exception {
    await(vertx.close());
  }

  private MongoSessionImpl sessionWithTimeouts(Duration retryTimeout, Duration closeAbortTimeout) {
    return new MongoSessionImpl(context, fakeClient(), driver.proxy(), null, retryTimeout, closeAbortTimeout);
  }

  @Test
  public void testUnknownCommitResultIsRetried() throws Exception {
    driver.commitErrors.add(unknownCommitResult(new MongoException("network error")));

    assertEquals("ok", await(session.withTransaction(client -> Future.succeededFuture("ok"))));
    assertEquals(2, driver.commits);
  }

  @Test
  public void testMaxCommitTimeExpiryIsNotRetried() throws Exception {
    final MongoException timeout = unknownCommitResult(new MongoExecutionTimeoutException(50, "operation exceeded time limit"));
    driver.commitErrors.add(timeout);

    assertSame(timeout, awaitFailure(session.withTransaction(client -> Future.succeededFuture("ok"))));
    assertEquals(1, driver.commits);

    // the session stays usable for further transactions
    assertEquals("ok", await(session.withTransaction(client -> Future.succeededFuture("ok"))));
    assertEquals(2, driver.commits);
  }

  @Test
  public void testManualCommitCanBeRetriedAfterUnknownResult() throws Exception {
    driver.commitErrors.add(unknownCommitResult(new MongoException("network error")));

    await(session.startTransaction());
    awaitFailure(session.commit());
    await(session.commit());
    assertEquals(2, driver.commits);
    assertTrue(awaitFailure(session.commit()) instanceof IllegalStateException);
  }

  @Test
  public void testAbortAfterUnknownCommitResult() throws Exception {
    driver.commitErrors.add(unknownCommitResult(new MongoException("network error")));

    await(session.startTransaction());
    awaitFailure(session.commit());
    await(session.abort());
    assertEquals(0, driver.aborts);
    // the abort gives up on the unknown commit
    assertEquals("Session is not in transaction", awaitFailure(session.commit()).getMessage());
    assertEquals(1, driver.commits);

    await(session.startTransaction());
    await(session.commit());
    assertEquals(2, driver.commits);
  }

  @Test
  public void testInvalidTransactionOptionsFailFuture() throws Exception {
    final TransactionOptions options = new TransactionOptions().setReadPreference("invalid");

    assertTrue(awaitFailure(session.startTransaction(options)) instanceof IllegalArgumentException);
    assertTrue(awaitFailure(session.withTransaction(client -> Future.succeededFuture("ok"), options)) instanceof IllegalArgumentException);
  }

  @Test
  public void testWriteConcernConversion() {
    assertEquals(WriteConcern.MAJORITY, writeConcern("majority"));
    assertEquals(new WriteConcern(2), writeConcern("2"));
    assertEquals(new WriteConcern("multiDC"), writeConcern("multiDC"));
    // predefined names are not mistaken for custom ones
    assertEquals(WriteConcern.ACKNOWLEDGED, writeConcern("acknowledged"));
    assertEquals(WriteConcern.W1, writeConcern("w1"));
  }

  @Test
  public void testManyTransientCommitErrorsSync() throws Exception {
    testManyTransientCommitErrors(false);
  }

  @Test
  public void testManyTransientCommitErrorsAsync() throws Exception {
    testManyTransientCommitErrors(true);
  }

  private void testManyTransientCommitErrors(boolean async) throws Exception {
    driver.async = async ? r -> context.runOnContext(v -> r.run()) : null;
    for (int i = 0; i < MANY_RETRIES; i++) {
      driver.commitErrors.add(transientError(new MongoException("write conflict")));
    }
    final AtomicInteger callbacks = new AtomicInteger();
    final AtomicInteger wrongContext = new AtomicInteger();

    final Future<String> result = onContext(() -> session.withTransaction(client -> {
      if (Vertx.currentContext() != context) {
        wrongContext.incrementAndGet();
      }
      callbacks.incrementAndGet();
      return Future.succeededFuture("ok");
    }));

    assertEquals("ok", await(result, 60));
    assertEquals(MANY_RETRIES + 1, callbacks.get());
    assertEquals(MANY_RETRIES + 1, driver.commits);
    assertEquals(0, driver.aborts);
    assertEquals(0, wrongContext.get());
  }

  @Test
  public void testManyUnknownCommitResultsSync() throws Exception {
    testManyUnknownCommitResults(false);
  }

  @Test
  public void testManyUnknownCommitResultsAsync() throws Exception {
    testManyUnknownCommitResults(true);
  }

  private void testManyUnknownCommitResults(boolean async) throws Exception {
    driver.async = async ? r -> context.runOnContext(v -> r.run()) : null;
    for (int i = 0; i < MANY_RETRIES; i++) {
      driver.commitErrors.add(unknownCommitResult(new MongoException("network error")));
    }
    final AtomicInteger callbacks = new AtomicInteger();
    final AtomicReference<Context> completionContext = new AtomicReference<>();

    final Future<String> result = onContext(() -> session.withTransaction(client -> {
      callbacks.incrementAndGet();
      return Future.succeededFuture("ok");
    }).andThen(ar -> completionContext.set(Vertx.currentContext())));

    assertEquals("ok", await(result, 60));
    assertEquals(1, callbacks.get());
    assertEquals(MANY_RETRIES + 1, driver.commits);
    assertSame(context, completionContext.get());
  }

  @Test
  public void testTransientCallbackErrorRerunsAfterAbort() throws Exception {
    final AtomicInteger callbacks = new AtomicInteger();

    final String result = await(session.withTransaction(client -> {
      if (callbacks.incrementAndGet() <= 2) {
        assertEquals(callbacks.get() - 1, driver.aborts);
        return Future.failedFuture(transientError(new MongoException("write conflict")));
      }
      return Future.succeededFuture("ok");
    }));

    assertEquals("ok", result);
    assertEquals(3, callbacks.get());
    assertEquals(2, driver.aborts);
    assertEquals(1, driver.commits);
  }

  @Test
  public void testTransientErrorRetriesStopAtDeadline() throws Exception {
    final MongoSessionImpl s = sessionWithTimeouts(Duration.ofMillis(200), Duration.ofSeconds(5));
    driver.commitError = () -> transientError(new MongoException("write conflict"));
    final AtomicInteger callbacks = new AtomicInteger();

    final Throwable failure = awaitFailure(s.withTransaction(client -> {
      callbacks.incrementAndGet();
      return Future.succeededFuture("ok");
    }));

    assertSame(driver.lastCommitError, failure);
    assertTrue(callbacks.get() > 1);
    assertEquals(callbacks.get(), driver.commits);
  }

  @Test
  public void testUnknownCommitResultRetriesStopAtDeadline() throws Exception {
    final MongoSessionImpl s = sessionWithTimeouts(Duration.ofMillis(200), Duration.ofSeconds(5));
    driver.commitError = () -> unknownCommitResult(new MongoException("network error"));
    final AtomicInteger callbacks = new AtomicInteger();

    final Throwable failure = awaitFailure(s.withTransaction(client -> {
      callbacks.incrementAndGet();
      return Future.succeededFuture("ok");
    }));

    assertSame(driver.lastCommitError, failure);
    assertEquals(1, callbacks.get());
    assertTrue(driver.commits > 1);
  }

  @Test
  public void testUnlabelledCallbackErrorIsNotRetried() throws Exception {
    final RuntimeException error = new RuntimeException("boom");
    final AtomicInteger callbacks = new AtomicInteger();

    assertSame(error, awaitFailure(session.withTransaction(client -> {
      callbacks.incrementAndGet();
      return Future.failedFuture(error);
    })));

    assertEquals(1, callbacks.get());
    assertEquals(1, driver.aborts);
    assertEquals(0, driver.commits);
  }

  @Test
  public void testUnlabelledCommitErrorIsNotRetried() throws Exception {
    final MongoException error = new MongoException("duplicate key");
    driver.commitErrors.add(error);

    assertSame(error, awaitFailure(session.withTransaction(client -> Future.succeededFuture("ok"))));

    assertEquals(1, driver.commits);
    assertEquals(0, driver.aborts);
  }

  @Test
  public void testWithTransactionNullOperationsThrows() {
    assertThrows(NullPointerException.class, () -> session.withTransaction(null));
    assertThrows(NullPointerException.class, () -> session.withTransaction(null, new TransactionOptions()));
  }

  @Test
  public void testAbortOnClosedSessionFails() throws Exception {
    // no active transaction on an open session: no-op
    await(session.abort());

    await(session.startTransaction());
    await(session.close());

    final Throwable failure = awaitFailure(session.abort());
    assertTrue(failure instanceof IllegalStateException);
    assertEquals("Session is closed", failure.getMessage());
    // the only abort is the one sent by close
    assertEquals(1, driver.aborts);
  }

  @Test
  public void testSessionClosedInFailingCallback() throws Exception {
    final RuntimeException error = new RuntimeException("boom");

    assertSame(error, awaitFailure(session.withTransaction(client -> session.close().compose(v -> Future.failedFuture(error)))));
  }

  @Test
  public void testSessionClosedInTransientFailingCallback() throws Exception {
    final AtomicInteger callbacks = new AtomicInteger();

    final Throwable failure = awaitFailure(session.withTransaction(client -> {
      callbacks.incrementAndGet();
      return session.close().compose(v -> Future.failedFuture(transientError(new MongoException("write conflict"))));
    }));

    assertEquals("Session is closed", failure.getMessage());
    assertEquals(1, callbacks.get());
  }

  @Test
  public void testSessionClosedInSucceedingCallback() throws Exception {
    final Throwable failure = awaitFailure(session.withTransaction(client -> session.close().map("ok")));

    assertEquals("Session is closed", failure.getMessage());
    assertEquals(0, driver.commits);
  }

  @Test
  public void testSessionClosedWithItsContext() throws Exception {
    final CloseFuture closeFuture = new CloseFuture();
    final ContextInternal ctx = ((VertxInternal) vertx).contextBuilder().withCloseFuture(closeFuture).build();
    final MongoSessionImpl s = new MongoSessionImpl(ctx, fakeClient(), driver.proxy(), null);

    await(closeFuture.close());

    assertEquals(1, driver.closes);
    assertEquals("Session is closed", awaitFailure(s.startTransaction()).getMessage());
  }

  @Test
  public void testCloseRemovesCloseHook() throws Exception {
    final Set<Closeable> hooks = ConcurrentHashMap.newKeySet();
    final CloseFuture closeFuture = new CloseFuture() {
      @Override
      public boolean add(Closeable closeable) {
        hooks.add(closeable);
        return super.add(closeable);
      }

      @Override
      public boolean remove(Closeable nested) {
        hooks.remove(nested);
        return super.remove(nested);
      }
    };
    final ContextInternal ctx = ((VertxInternal) vertx).contextBuilder().withCloseFuture(closeFuture).build();
    final MongoSessionImpl s = new MongoSessionImpl(ctx, fakeClient(), driver.proxy(), null);
    assertEquals(1, hooks.size());

    await(s.close());

    assertTrue(hooks.isEmpty());
  }

  @Test
  public void testSessionCloseHookOnCallingContext() throws Exception {
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    try {
      final CloseFuture closeFuture = new CloseFuture();
      final ContextInternal ctx = ((VertxInternal) vertx).contextBuilder().withCloseFuture(closeFuture).build();
      final Promise<MongoSession> started = Promise.promise();
      ctx.runOnContext(v -> client.startSession().onComplete(started));
      final MongoSession s = await(started.future());

      await(closeFuture.close());

      assertEquals(1, driver.closes);
      assertEquals("Session is closed", awaitFailure(s.startTransaction()).getMessage());
    } finally {
      await(client.close());
    }
  }

  @Test
  public void testCloseWaitsForAbort() throws Exception {
    final LinkedBlockingQueue<Runnable> pending = new LinkedBlockingQueue<>();
    await(session.startTransaction());
    driver.async = pending::add;

    final Future<Void> closed = session.close();

    assertEquals(1, driver.aborts);
    assertFalse(closed.isComplete());
    assertEquals(0, driver.closes);
    assertEquals("Session is closed", awaitFailure(session.commit()).getMessage());

    pending.take().run();
    await(closed);
    assertEquals(1, driver.closes);
  }

  @Test
  public void testCloseGivesUpOnAbortWithoutReply() throws Exception {
    final MongoSessionImpl s = sessionWithTimeouts(Duration.ofSeconds(120), Duration.ofMillis(100));
    await(s.startTransaction());
    // the abort never completes
    driver.async = task -> {
    };

    await(s.close());

    assertEquals(1, driver.aborts);
    assertEquals(1, driver.closes);
  }

  @Test
  public void testCloseTwiceClosesDriverSessionOnce() throws Exception {
    await(session.startTransaction());

    await(session.close());
    await(session.close());

    assertEquals(1, driver.aborts);
    assertEquals(1, driver.closes);
  }

  @Test
  public void testClosingContextWaitsForAbort() throws Exception {
    final LinkedBlockingQueue<Runnable> pending = new LinkedBlockingQueue<>();
    final CloseFuture closeFuture = new CloseFuture();
    final ContextInternal ctx = ((VertxInternal) vertx).contextBuilder().withCloseFuture(closeFuture).build();
    final MongoSessionImpl s = new MongoSessionImpl(ctx, fakeClient(), driver.proxy(), null);
    await(s.startTransaction());
    driver.async = pending::add;

    // an explicit close is in flight when the context closes
    final Future<Void> sessionClosed = s.close();
    final Future<Void> contextClosed = closeFuture.close();

    assertFalse(sessionClosed.isComplete());
    assertFalse(contextClosed.isComplete());

    pending.take().run();
    await(sessionClosed);
    await(contextClosed);
    assertEquals(1, driver.aborts);
    assertEquals(1, driver.closes);
  }

  @Test
  public void testClientCloseAbortsOpenSessions() throws Exception {
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    final MongoSession s = await(client.startSession());
    await(s.startTransaction());

    await(client.close());

    assertEquals(1, driver.aborts);
    assertEquals(1, driver.closes);
    assertEquals("Session is closed", awaitFailure(s.commit()).getMessage());
  }

  @Test
  public void testClientCloseWaitsForSessionAbort() throws Exception {
    final LinkedBlockingQueue<Runnable> pending = new LinkedBlockingQueue<>();
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    final MongoSession s = await(client.startSession());
    await(s.startTransaction());
    driver.async = pending::add;

    final Future<Void> closed = client.close();

    assertEquals(1, driver.aborts);
    assertFalse(closed.isComplete());

    pending.take().run();
    await(closed);
    assertEquals(1, driver.closes);
  }

  @Test
  public void testClientCloseSkipsSessionsAlreadyClosed() throws Exception {
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    final MongoSession s = await(client.startSession());
    await(s.close());

    await(client.close());

    assertEquals(1, driver.closes);
  }

  @Test
  public void testStartSessionFailsOnStandalone() throws Exception {
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    try {
      client.clusterType = ClusterType.STANDALONE;

      assertTrue(awaitFailure(client.startSession()) instanceof IllegalStateException);
      assertTrue(awaitFailure(client.withTransaction(c -> Future.succeededFuture())) instanceof IllegalStateException);
      assertEquals(0, client.sessionsStarted.get());
    } finally {
      await(client.close());
    }
  }

  @Test
  public void testClientWithTransactionNullOperationsThrows() throws Exception {
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    try {
      assertThrows(NullPointerException.class, () -> client.withTransaction(null));
      assertThrows(NullPointerException.class, () -> client.withTransaction(null, new ClientSessionOptions()));
      assertEquals(0, client.sessionsStarted.get());
    } finally {
      await(client.close());
    }
  }

  @Test
  public void testTransactionOptionsConversion() {
    final TransactionOptions options = new TransactionOptions()
      .setReadConcernLevel("snapshot")
      .setWriteConcern("majority")
      .setReadPreference("secondaryPreferred")
      .setMaxCommitTime(5, TimeUnit.SECONDS);

    final var driverOptions = options.toMongoDriverObject();
    assertEquals(ReadConcern.SNAPSHOT, driverOptions.getReadConcern());
    assertEquals(WriteConcern.MAJORITY, driverOptions.getWriteConcern());
    assertEquals(ReadPreference.secondaryPreferred(), driverOptions.getReadPreference());
    assertEquals(5000L, driverOptions.getMaxCommitTime(TimeUnit.MILLISECONDS).longValue());

    final var empty = new TransactionOptions().toMongoDriverObject();
    assertNull(empty.getReadConcern());
    assertNull(empty.getWriteConcern());
    assertNull(empty.getReadPreference());
    assertNull(empty.getMaxCommitTime(TimeUnit.MILLISECONDS));
  }

  @Test
  public void testClientSessionOptionsConversion() {
    final TransactionOptions tx = transactionOptions();
    final var driverOptions = new ClientSessionOptions().setCausallyConsistent(true).setSnapshot(false).setDefaultTransactionOptions(tx).toMongoDriverObject();
    assertEquals(Boolean.TRUE, driverOptions.isCausallyConsistent());
    assertNotEquals(Boolean.TRUE, driverOptions.isSnapshot());
    assertEquals(tx.toMongoDriverObject(), driverOptions.getDefaultTransactionOptions());

    assertEquals(Boolean.TRUE, new ClientSessionOptions().setSnapshot(true).toMongoDriverObject().isSnapshot());
    assertNotEquals(Boolean.TRUE, new ClientSessionOptions().setCausallyConsistent(false).toMongoDriverObject().isCausallyConsistent());

    final var empty = new ClientSessionOptions().toMongoDriverObject();
    assertNull(empty.isCausallyConsistent());
    assertNull(empty.isSnapshot());
    assertEquals(JsonObject.of(), new ClientSessionOptions().toJson());
  }

  @Test
  public void testClientSessionOptionsCopyIsDeep() {
    final TransactionOptions tx = transactionOptions();
    final ClientSessionOptions options = new ClientSessionOptions().setCausallyConsistent(true).setSnapshot(false).setDefaultTransactionOptions(tx);

    final ClientSessionOptions copy = new ClientSessionOptions(options);
    assertEquals(options, copy);
    assertEquals(options.hashCode(), copy.hashCode());
    assertNotSame(tx, copy.getDefaultTransactionOptions());

    tx.setWriteConcern("1");
    assertEquals("majority", copy.getDefaultTransactionOptions().getWriteConcern());
    assertNotEquals(options, copy);
    assertNull(new ClientSessionOptions(new ClientSessionOptions()).getDefaultTransactionOptions());
  }

  @Test
  public void testOptionsEqualityAndJson() {
    final TransactionOptions tx = transactionOptions();
    assertEquals(tx, new TransactionOptions(tx));
    assertEquals(tx.hashCode(), new TransactionOptions(tx).hashCode());
    assertNotEquals(tx, new TransactionOptions(tx).setReadConcernLevel("local"));
    assertNotEquals(tx, new TransactionOptions(tx).setWriteConcern("1"));
    assertNotEquals(tx, new TransactionOptions(tx).setReadPreference("secondary"));
    assertNotEquals(tx, new TransactionOptions(tx).setMaxCommitTimeMillis(1L));
    assertNotEquals("majority", tx);

    final ClientSessionOptions options = new ClientSessionOptions().setCausallyConsistent(true).setSnapshot(false).setDefaultTransactionOptions(tx);
    assertNotEquals(options, new ClientSessionOptions(options).setCausallyConsistent(false));
    assertNotEquals(options, new ClientSessionOptions(options).setSnapshot(true));
    assertNotEquals(options, new ClientSessionOptions(options).setDefaultTransactionOptions(null));
    assertNotEquals(options, tx);

    final JsonObject json = JsonObject.of("causallyConsistent", true, "snapshot", false, "defaultTransactionOptions",
      JsonObject.of("readConcernLevel", "majority", "writeConcern", "majority", "readPreference", "primary", "maxCommitTimeMillis", 5000L));
    assertEquals(json, options.toJson());
    assertEquals(options, new ClientSessionOptions(json));
    assertEquals(tx, new TransactionOptions(tx.toJson()));
  }

  @Test
  public void testSnapshotSessionRejectsTransactions() throws Exception {
    final MongoSessionImpl snapshot = new MongoSessionImpl(context, fakeClient(), driver.proxy(), new ClientSessionOptions().setSnapshot(true));
    final AtomicInteger callbacks = new AtomicInteger();

    assertTrue(awaitFailure(snapshot.startTransaction()).getMessage().contains("Snapshot"));
    assertTrue(awaitFailure(snapshot.withTransaction(client -> {
      callbacks.incrementAndGet();
      return Future.succeededFuture("ok");
    })).getMessage().contains("Snapshot"));
    assertEquals(0, callbacks.get());
    assertEquals("NONE", driver.state);

    final MongoSessionImpl notSnapshot = new MongoSessionImpl(context, fakeClient(), driver.proxy(), new ClientSessionOptions().setSnapshot(false));
    assertEquals("ok", await(notSnapshot.withTransaction(client -> Future.succeededFuture("ok"))));
  }

  @Test
  public void testTransactionOptionsReachDriver() throws Exception {
    final TransactionOptions options = new TransactionOptions().setMaxCommitTimeMillis(5000L);

    await(session.startTransaction(options));
    assertEquals(Collections.singletonList(options.toMongoDriverObject()), driver.startTransactionArgs);
    await(session.commit());

    await(session.startTransaction());
    assertEquals(Collections.emptyList(), driver.startTransactionArgs);
    await(session.commit());

    options.setMaxCommitTimeMillis(6000L);
    await(session.withTransaction(client -> Future.succeededFuture("ok"), options));
    assertEquals(Collections.singletonList(options.toMongoDriverObject()), driver.startTransactionArgs);

    // null options mean the session defaults
    await(session.startTransaction((TransactionOptions) null));
    assertEquals(Collections.emptyList(), driver.startTransactionArgs);
    await(session.commit());
    await(session.withTransaction(client -> Future.succeededFuture("ok"), (TransactionOptions) null));
    assertEquals(Collections.emptyList(), driver.startTransactionArgs);
  }

  @Test
  public void testSessionStateChecks() throws Exception {
    await(session.startTransaction());
    assertEquals("Session is already in transaction", awaitFailure(session.startTransaction()).getMessage());
    assertTrue(awaitFailure(session.withTransaction(client -> Future.succeededFuture("ok"))).getMessage().contains("already active"));
    await(session.abort());
    assertEquals(1, driver.aborts);

    // the aborted transaction no longer counts as active
    assertEquals("Session is not in transaction", awaitFailure(session.commit()).getMessage());
    assertEquals("ok", await(session.withTransaction(client -> Future.succeededFuture("ok"))));
    // a committed transaction no longer counts as active either
    assertEquals("Session is not in transaction", awaitFailure(session.commit()).getMessage());
    await(session.abort());
    assertEquals(1, driver.aborts);

    await(session.close());
    assertEquals("Session is closed", awaitFailure(session.startTransaction()).getMessage());
    assertEquals("Session is closed", awaitFailure(session.commit()).getMessage());
    assertEquals("Session is closed", awaitFailure(session.withTransaction(client -> Future.succeededFuture("ok"))).getMessage());
    assertEquals(1, driver.commits);
  }

  @Test
  public void testCommitNotRetryableAfterOtherError() throws Exception {
    driver.commitErrors.add(new MongoException("duplicate key"));

    await(session.startTransaction());
    awaitFailure(session.commit());
    assertEquals("Session is not in transaction", awaitFailure(session.commit()).getMessage());
    assertEquals(1, driver.commits);
  }

  @Test
  public void testDriverExceptionsFailFutures() throws Exception {
    final IllegalStateException error = new IllegalStateException("driver");

    driver.failures.put("startTransaction", error);
    assertSame(error, awaitFailure(session.startTransaction()));
    assertEquals("Session is not in transaction", awaitFailure(session.commit()).getMessage());

    await(session.startTransaction());
    driver.failures.put("commitTransaction", error);
    assertSame(error, awaitFailure(session.commit()));
    driver.failures.put("abortTransaction", error);
    assertSame(error, awaitFailure(session.abort()));
    // the failed abort still ends the transaction
    assertEquals("Session is not in transaction", awaitFailure(session.commit()).getMessage());

    driver.failures.put("close", error);
    assertSame(error, awaitFailure(session.close()));
    assertEquals("Session is closed", awaitFailure(session.startTransaction()).getMessage());
    assertEquals(0, driver.commits);
  }

  @Test
  public void testCallbackReturningNullOrThrowingFails() throws Exception {
    final RuntimeException error = new RuntimeException("boom");

    assertTrue(awaitFailure(session.withTransaction(client -> null)) instanceof IllegalStateException);
    assertSame(error, awaitFailure(session.withTransaction(client -> {
      throw error;
    })));
    assertEquals(2, driver.aborts);
    assertEquals(0, driver.commits);
  }

  @Test
  public void testResultOfCommittedAttempt() throws Exception {
    driver.commitErrors.add(transientError(new MongoException("write conflict")));
    final AtomicInteger callbacks = new AtomicInteger();

    assertEquals("attempt 2", await(session.withTransaction(client -> Future.succeededFuture("attempt " + callbacks.incrementAndGet()))));
  }

  @Test
  public void testCallerContextUsedForRetriesAndCompletion() throws Exception {
    final ExecutorService driverThread = Executors.newSingleThreadExecutor();
    try {
      // like the real driver, publishers complete on a non Vert.x thread
      driver.async = driverThread;
      driver.commitErrors.add(transientError(new MongoException("write conflict")));
      final ContextInternal caller = ((VertxInternal) vertx).createEventLoopContext();
      final List<Context> callbackContexts = new CopyOnWriteArrayList<>();
      final BlockingQueue<Promise<String>> callbackResults = new LinkedBlockingQueue<>();
      final Promise<Context> completion = Promise.promise();

      caller.runOnContext(v -> session.withTransaction(client -> {
        callbackContexts.add(Vertx.currentContext());
        final Promise<String> promise = Promise.promise();
        callbackResults.add(promise);
        return promise.future();
      }).onComplete(ar -> completion.complete(Vertx.currentContext())));

      // the callback futures complete on a non Vert.x thread, after withTransaction listens to them
      for (int i = 0; i < 2; i++) {
        final Promise<String> promise = callbackResults.poll(10, TimeUnit.SECONDS);
        awaitTasks(caller);
        assertNotNull(promise);
        promise.complete("ok");
      }

      assertSame(caller, await(completion.future()));
      assertEquals(Arrays.asList(caller, caller), callbackContexts);
      assertEquals(2, driver.commits);
    } finally {
      driverThread.shutdownNow();
    }
  }

  @Test
  public void testManualCommitAndAbortCompleteOnCallerContext() throws Exception {
    // the test thread completes the driver publishers, after the session listens to them
    final BlockingQueue<Runnable> emissions = new LinkedBlockingQueue<>();
    driver.async = emissions::add;
    final ContextInternal caller = ((VertxInternal) vertx).createEventLoopContext();
    final List<Context> contexts = new CopyOnWriteArrayList<>();

    caller.runOnContext(v -> session.startTransaction()
      .compose(v1 -> session.commit())
      .andThen(ar -> contexts.add(Vertx.currentContext()))
      .compose(v2 -> session.startTransaction())
      .compose(v3 -> session.abort())
      .onComplete(ar -> contexts.add(Vertx.currentContext())));

    for (int i = 0; i < 2; i++) {
      final Runnable emission = emissions.poll(10, TimeUnit.SECONDS);
      awaitTasks(caller);
      assertNotNull(emission);
      emission.run();
    }

    awaitCondition(() -> contexts.size() == 2);
    assertEquals(Arrays.asList(caller, caller), contexts);
    assertEquals(1, driver.commits);
    assertEquals(1, driver.aborts);
  }

  @Test
  public void testClientWithTransactionClosesSession() throws Exception {
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    try {
      assertEquals("ok", await(client.withTransaction(c -> Future.succeededFuture("ok"))));
      assertEquals(1, driver.closes);

      final RuntimeException error = new RuntimeException("boom");
      assertSame(error, awaitFailure(client.withTransaction(c -> Future.failedFuture(error), new ClientSessionOptions())));
      assertEquals(2, driver.closes);

      // the session options reach the session
      final Throwable failure = awaitFailure(client.withTransaction(c -> Future.succeededFuture("ok"), new ClientSessionOptions().setSnapshot(true)));
      assertTrue(failure.getMessage().contains("Snapshot"));
      assertEquals(3, driver.closes);
      assertEquals(1, driver.commits);
    } finally {
      await(client.close());
    }
  }

  @Test
  public void testSessionScopedClient() throws Exception {
    final FakeMongoClient client = new FakeMongoClient(vertx, driver);
    try {
      assertThrows(NullPointerException.class, () -> client.startSession(null));

      final MongoSession s = await(client.startSession());
      final MongoClient scoped = s.client();
      assertNotSame(client, scoped);
      final AtomicReference<MongoClient> seen = new AtomicReference<>();
      await(s.withTransaction(c -> {
        seen.set(c);
        return Future.succeededFuture();
      }));
      assertSame(scoped, seen.get());

      assertTrue(awaitFailure(scoped.startSession()).getMessage().contains("nested session"));
      assertTrue(awaitFailure(scoped.withTransaction(c -> Future.succeededFuture())).getMessage().contains("nested session"));
      assertTrue(awaitFailure(scoped.createDefaultGridFsBucketService()).getMessage().contains("GridFS"));
      assertEquals(1, client.sessionsStarted.get());
      await(s.close());
    } finally {
      await(client.close());
    }
  }

  private <T> Future<T> onContext(Supplier<Future<T>> action) {
    final Promise<T> promise = Promise.promise();
    context.runOnContext(v -> action.get().onComplete(promise));
    return promise.future();
  }

  private static MongoClient fakeClient() {
    return (MongoClient) Proxy.newProxyInstance(MongoSessionImplTest.class.getClassLoader(),
      new Class<?>[]{MongoClient.class}, (proxy, method, args) -> null);
  }

  private static TransactionOptions transactionOptions() {
    return new TransactionOptions().setReadConcernLevel("majority").setWriteConcern("majority").setReadPreference("primary").setMaxCommitTimeMillis(5000L);
  }

  private static WriteConcern writeConcern(String value) {
    return new TransactionOptions().setWriteConcern(value).toMongoDriverObject().getWriteConcern();
  }

  private static MongoException unknownCommitResult(MongoException e) {
    e.addLabel(UNKNOWN_COMMIT_RESULT);
    return e;
  }

  private static MongoException transientError(MongoException e) {
    e.addLabel(TRANSIENT_TRANSACTION_ERROR);
    return e;
  }

  // waits until the tasks already queued on the context have run
  private static void awaitTasks(Context context) throws Exception {
    final Promise<Void> barrier = Promise.promise();
    context.runOnContext(v -> barrier.complete());
    await(barrier.future());
  }

  private static void awaitCondition(BooleanSupplier condition) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean() && System.nanoTime() - deadline < 0) {
      Thread.sleep(10);
    }
  }

  private static <T> T await(Future<T> future) throws Exception {
    return await(future, 10);
  }

  private static <T> T await(Future<T> future, int seconds) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(seconds, TimeUnit.SECONDS);
  }

  private static Throwable awaitFailure(Future<?> future) throws Exception {
    try {
      await(future);
    } catch (ExecutionException e) {
      return e.getCause();
    }
    throw new AssertionError("Expected a failure");
  }

  /**
   * A client whose driver hands out fake sessions.
   */
  private static class FakeMongoClient extends MongoClientImpl {

    final AtomicInteger sessionsStarted = new AtomicInteger();
    volatile ClusterType clusterType = ClusterType.REPLICA_SET;

    @SuppressWarnings("ReactiveStreamsPublisherImplementation")
    FakeMongoClient(Vertx vertx, FakeDriverSession driver) {
      super(vertx, JsonObject.of("connection_string", "mongodb://localhost:27018"), UUID.randomUUID().toString());
      mongo = (com.mongodb.reactivestreams.client.MongoClient) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{com.mongodb.reactivestreams.client.MongoClient.class}, (proxy, method, args) -> {
          if (method.getName().equals("startSession")) {
            sessionsStarted.incrementAndGet();
            final ClientSession session = driver.proxy();
            return (Publisher<ClientSession>) subscriber -> {
              subscriber.onSubscribe(FakeDriverSession.NO_OP);
              subscriber.onNext(session);
              subscriber.onComplete();
            };
          }
          if (method.getName().equals("getClusterDescription")) {
            return new ClusterDescription(ClusterConnectionMode.MULTIPLE, clusterType, Collections.emptyList());
          }
          return null;
        });
    }
  }

  /**
   * Mimics the transaction state machine of the driver session.
   */
  private static class FakeDriverSession {

    static final Subscription NO_OP = new Subscription() {
      @Override
      public void request(long n) {
      }

      @Override
      public void cancel() {
      }
    };

    final Deque<Throwable> commitErrors = new ArrayDeque<>();
    Supplier<Throwable> commitError = commitErrors::poll;
    Throwable lastCommitError;
    // when set, publishers complete asynchronously on this executor
    Executor async;
    // a method name mapped to the exception it throws once
    final Map<String, RuntimeException> failures = new HashMap<>();
    List<Object> startTransactionArgs;
    String state = "NONE";
    int commits;
    int aborts;
    int closes;

    ClientSession proxy() {
      return (ClientSession) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{ClientSession.class}, (proxy, method, args) -> {
          final RuntimeException failure = failures.remove(method.getName());
          if (failure != null) {
            throw failure;
          }
          switch (method.getName()) {
            case "startTransaction":
              if (state.equals("IN")) {
                throw new IllegalStateException("Transaction already in progress");
              }
              state = "IN";
              startTransactionArgs = args == null ? Collections.emptyList() : Arrays.asList(args);
              return null;
            case "commitTransaction":
              if (state.equals("NONE") || state.equals("ABORTED")) {
                throw new IllegalStateException("There is no transaction started");
              }
              state = "COMMITTED";
              commits++;
              lastCommitError = commitError.get();
              return publisher(lastCommitError);
            case "abortTransaction":
              if (!state.equals("IN")) {
                throw new IllegalStateException("Cannot call abortTransaction in state " + state);
              }
              state = "ABORTED";
              aborts++;
              return publisher(null);
            case "hasActiveTransaction":
              return state.equals("IN");
            case "close":
              closes++;
              return null;
            default:
              return null;
          }
        });
    }

    @SuppressWarnings("ReactiveStreamsPublisherImplementation")
    private Publisher<Void> publisher(Throwable error) {
      return subscriber -> {
        subscriber.onSubscribe(NO_OP);
        final Runnable emit = () -> {
          if (error != null) {
            subscriber.onError(error);
          } else {
            subscriber.onComplete();
          }
        };
        if (async != null) {
          async.execute(emit);
        } else {
          emit.run();
        }
      };
    }
  }
}
