/*
 * Copyright 2014 Red Hat, Inc.
 *
 *  All rights reserved. This program and the accompanying materials
 *  are made available under the terms of the Eclipse Public License v1.0
 *  and Apache License v2.0 which accompanies this distribution.
 *
 *  The Eclipse Public License is available at
 *  http://www.eclipse.org/legal/epl-v10.html
 *
 *  The Apache License v2.0 is available at
 *  http://www.opensource.org/licenses/apache2.0.php
 *
 *  You may elect to redistribute this code under either of these licenses.
 */

package io.vertx.ext.mongo.impl;

import com.mongodb.MongoException;
import com.mongodb.TransactionOptions;
import com.mongodb.reactivestreams.client.ClientSession;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.internal.CloseableResource;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.VertxInternal;
import io.vertx.ext.mongo.ClientSessionOptions;
import io.vertx.ext.mongo.MongoClient;
import io.vertx.ext.mongo.MongoSession;
import org.reactivestreams.Publisher;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

public class MongoSessionImpl implements MongoSession {

  private enum TxState {
    NONE,
    ACTIVE,
    // the last commit ended with an unknown result and may be retried
    COMMIT_RETRYABLE
  }

  private static final Duration TRANSACTION_RETRY_TIMEOUT = Duration.ofSeconds(120);
  private static final Duration CLOSE_ABORT_TIMEOUT = Duration.ofSeconds(5);
  static final String UNKNOWN_TRANSACTION_COMMIT_RESULT = "UnknownTransactionCommitResult";

  // the context that started the session, the session is closed with it
  private final ContextInternal context;
  // null when the context was already closing
  private final CloseableResource<MongoSession> registration;
  private final VertxInternal vertx;

  private final MongoClient delegate;
  private final boolean snapshot;
  private final ClientSession session;
  private final AtomicReference<TxState> txState = new AtomicReference<>(TxState.NONE);
  private final AtomicBoolean closed = new AtomicBoolean();
  private final Promise<Void> closePromise = Promise.promise();
  private final long retryTimeoutNanos;
  private final long closeAbortTimeoutMillis;

  public MongoSessionImpl(ContextInternal context, MongoClient delegate, ClientSession session, ClientSessionOptions sessionOptions) {
    this(context, delegate, session, sessionOptions, TRANSACTION_RETRY_TIMEOUT, CLOSE_ABORT_TIMEOUT);
  }

  /**
   * Visible for testing.
   *
   * @param retryTimeout      how long {@code withTransaction} keeps retrying
   * @param closeAbortTimeout how long {@code close} waits for the abort of an active transaction
   */
  public MongoSessionImpl(ContextInternal context, MongoClient delegate, ClientSession session, ClientSessionOptions sessionOptions,
                          Duration retryTimeout, Duration closeAbortTimeout) {
    Objects.requireNonNull(context);
    Objects.requireNonNull(delegate);
    Objects.requireNonNull(session);
    this.context = context;
    this.vertx = context.owner();
    this.delegate = delegate;
    this.session = session;
    this.snapshot = sessionOptions != null && Boolean.TRUE.equals(sessionOptions.getSnapshot());

    this.retryTimeoutNanos = retryTimeout.toNanos();
    this.closeAbortTimeoutMillis = closeAbortTimeout.toMillis();

    this.registration = context.registerResource(new CloseableResource<>() {
      @Override
      public MongoSession get() {
        return MongoSessionImpl.this;
      }

      @Override
      public Future<Void> shutdown(Duration timeout) {
        return doClose();
      }
    });
  }

  /**
   * @return a future completed once the session is closed
   */
  Future<Void> closed() {
    return closePromise.future();
  }

  @Override
  public MongoClient client() {
    return delegate;
  }

  @Override
  public <T> Future<@Nullable T> withTransaction(Function<MongoClient, Future<@Nullable T>> operations) {
    return withTransaction(operations, (TransactionOptions) null);
  }

  @Override
  public <T> Future<@Nullable T> withTransaction(Function<MongoClient, Future<@Nullable T>> operations, io.vertx.ext.mongo.TransactionOptions options) {
    TransactionOptions driverOptions;
    try {
      driverOptions = options != null ? options.toMongoDriverObject() : null;
    } catch (Exception e) {
      return Future.failedFuture(e);
    }
    return withTransaction(operations, driverOptions);
  }

  private <T> Future<@Nullable T> withTransaction(Function<MongoClient, Future<@Nullable T>> operations, TransactionOptions options) {
    Objects.requireNonNull(operations, "operations cannot be null");
    if (closed.get()) {
      return sessionClosed();
    }
    if (txState.get() == TxState.ACTIVE) {
      return Future.failedFuture(new IllegalStateException(
        "A transaction is already active on this session. Use client() with startTransaction()/commit()/abort() for manual control."));
    }

    return new TransactionRun<>(this, vertx.getOrCreateContext(), operations, options, System.nanoTime() + retryTimeoutNanos).start();
  }

  static boolean hasErrorLabel(Throwable t, String label) {
    return t instanceof MongoException && ((MongoException) t).hasErrorLabel(label);
  }

  @Override
  public Future<Void> startTransaction() {
    return startTransaction((TransactionOptions) null);
  }

  @Override
  public Future<Void> startTransaction(io.vertx.ext.mongo.TransactionOptions transactionOptions) {
    TransactionOptions driverOptions;
    try {
      driverOptions = transactionOptions != null ? transactionOptions.toMongoDriverObject() : null;
    } catch (Exception e) {
      return Future.failedFuture(e);
    }
    return startTransaction(driverOptions);
  }

  Future<Void> startTransaction(TransactionOptions transactionOptions) {
    if (closed.get()) {
      return sessionClosed();
    }
    if (snapshot) {
      return Future.failedFuture(new IllegalStateException("Snapshot sessions are read-only and do not support transactions"));
    }
    if (txState.get() == TxState.ACTIVE) {
      return alreadyHasTransaction();
    }

    try {
      if (transactionOptions != null) {
        session.startTransaction(transactionOptions);
      } else {
        session.startTransaction();
      }
      txState.set(TxState.ACTIVE);
      return Future.succeededFuture();
    } catch (Exception e) {
      return Future.failedFuture(e);
    }
  }

  @Override
  public Future<Void> commit() {
    if (closed.get()) {
      return sessionClosed();
    }
    if (txState.get() == TxState.NONE) {
      return noTransaction();
    }

    Publisher<Void> publisher;
    try {
      publisher = session.commitTransaction();
    } catch (Exception e) {
      return Future.failedFuture(e);
    }
    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    // once commit was attempted the transaction can no longer be aborted, only the commit retried
    return promise.future().andThen(ar -> txState.set(
      ar.failed() && hasErrorLabel(ar.cause(), UNKNOWN_TRANSACTION_COMMIT_RESULT) ? TxState.COMMIT_RETRYABLE : TxState.NONE));
  }

  @Override
  public Future<Void> abort() {
    if (closed.get()) {
      return sessionClosed();
    }
    // an abort gives up the retry of the last commit
    if (txState.compareAndSet(TxState.COMMIT_RETRYABLE, TxState.NONE) || txState.get() == TxState.NONE) {
      return Future.succeededFuture();
    }

    Publisher<Void> publisher;
    try {
      publisher = session.abortTransaction();
    } catch (Exception e) {
      txState.set(TxState.NONE);
      return Future.failedFuture(e);
    }
    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future().andThen(ar -> txState.set(TxState.NONE));
  }

  private <T> Future<T> sessionClosed() {
    return Future.failedFuture(new IllegalStateException("Session is closed"));
  }

  private <T> Future<T> noTransaction() {
    return Future.failedFuture(new IllegalStateException("Session is not in transaction"));
  }

  private <T> Future<T> alreadyHasTransaction() {
    return Future.failedFuture(new IllegalStateException("Session is already in transaction"));
  }

  @Override
  public Future<Void> close() {
    Promise<Void> promise = vertx.promise();
    doClose().onComplete(promise);
    return promise.future();
  }

  private Future<Void> doClose() {
    if (closed.compareAndSet(false, true)) {
      txState.set(TxState.NONE);
      abortActiveTransaction().onComplete(ar -> {
        try {
          session.close();
          closePromise.succeed();
        } catch (Exception e) {
          closePromise.fail(e);
        }
        // deregistered only now, so that a closing context waits for the abort
        if (registration != null) {
          registration.shutdown(Duration.ZERO);
        }
      });
    }
    return closePromise.future();
  }

  /**
   * Aborts the transaction the driver session still has open. The future always succeeds: when the abort
   * completes, fails, or takes longer than the close abort timeout.
   */
  private Future<Void> abortActiveTransaction() {
    Publisher<Void> publisher;
    try {
      if (!session.hasActiveTransaction()) {
        return Future.succeededFuture();
      }
      publisher = session.abortTransaction();
    } catch (Exception e) {
      return Future.succeededFuture();
    }
    Promise<Void> done = Promise.promise();
    // a context timer has no close hook, so it still fires while the context is closing
    long timer = context.setTimer(closeAbortTimeoutMillis, id -> done.tryComplete());
    Promise<Void> aborted = Promise.promise();
    aborted.future().onComplete(ar -> {
      vertx.cancelTimer(timer);
      done.tryComplete();
    });
    publisher.subscribe(new CompletionSubscriber<>(aborted));
    return done.future();
  }

}
