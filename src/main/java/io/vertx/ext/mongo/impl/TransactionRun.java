package io.vertx.ext.mongo.impl;

import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.TransactionOptions;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.internal.ContextInternal;
import io.vertx.ext.mongo.MongoClient;

import java.util.function.Function;

import static io.vertx.ext.mongo.impl.MongoSessionImpl.UNKNOWN_TRANSACTION_COMMIT_RESULT;
import static io.vertx.ext.mongo.impl.MongoSessionImpl.hasErrorLabel;

/**
 * Drives one {@code withTransaction} call. Retries are dispatched with {@code runOnContext}, so neither the
 * stack nor the future chain grows with the number of retries, whether the driver completes synchronously or not.
 */
class TransactionRun<T> {

  private static final String TRANSIENT_TRANSACTION_ERROR = "TransientTransactionError";

  private final MongoSessionImpl session;
  private final ContextInternal callerContext;
  private final Function<MongoClient, Future<@Nullable T>> operations;
  private final TransactionOptions options;
  private final long deadline;
  private final Promise<T> result;
  private T value;

  TransactionRun(MongoSessionImpl session, ContextInternal callerContext, Function<MongoClient, Future<@Nullable T>> operations, TransactionOptions options, long deadline) {
    this.session = session;
    this.callerContext = callerContext;
    this.operations = operations;
    this.options = options;
    this.deadline = deadline;
    this.result = callerContext.promise();
  }

  Future<T> start() {
    attempt();
    return result.future();
  }

  private void attempt() {
    Future<Void> started = session.startTransaction(options);
    if (started.failed()) {
      result.fail(started.cause());
      return;
    }
    applyOperations().onComplete(ar -> {
      if (ar.succeeded()) {
        value = ar.result();
        commitAttempt();
      } else {
        Throwable err = ar.cause();
        session.abort().onComplete(aborted -> retryOrFail(err));
      }
    });
  }

  private Future<@Nullable T> applyOperations() {
    try {
      Future<T> future = operations.apply(session.client());
      if (future == null) {
        return Future.failedFuture(new IllegalStateException("The operations function returned a null Future"));
      }
      return future;
    } catch (Throwable t) {
      return Future.failedFuture(t);
    }
  }

  private void commitAttempt() {
    session.commit().onComplete(ar -> {
      if (ar.succeeded()) {
        result.complete(value);
        return;
      }
      Throwable err = ar.cause();
      // a commit that exceeded maxCommitTime must not be retried
      if (!(err instanceof MongoExecutionTimeoutException)
        && hasErrorLabel(err, UNKNOWN_TRANSACTION_COMMIT_RESULT)
        && beforeDeadline()) {
        callerContext.runOnContext(v -> commitAttempt());
      } else {
        retryOrFail(err);
      }
    });
  }

  private void retryOrFail(Throwable err) {
    if (hasErrorLabel(err, TRANSIENT_TRANSACTION_ERROR) && beforeDeadline()) {
      callerContext.runOnContext(v -> attempt());
    } else {
      result.fail(err);
    }
  }

  private boolean beforeDeadline() {
    return System.nanoTime() - deadline < 0;
  }
}
