package io.vertx.ext.mongo.tests;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.MongoQueryException;
import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.mongo.ClientSessionOptions;
import io.vertx.ext.mongo.MongoClient;
import io.vertx.ext.mongo.MongoSession;
import io.vertx.ext.mongo.TransactionOptions;
import io.vertx.ext.mongo.impl.config.MongoClientOptionsParser;
import org.bson.types.ObjectId;
import org.junit.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class MongoClientWithTransactionTest extends MongoClientTestBase {

  @Override
  public void setUp() throws Exception {
    super.setUp();
    final JsonObject config = getConfig();
    config.put("useObjectId", true);
    useObjectId = true;
    final MongoClientSettings settings = new MongoClientOptionsParser(vertx, config).settings();
    mongoClient = MongoClient.createWithMongoSettings(vertx, config, UUID.randomUUID().toString(), settings);
    final CountDownLatch latch = new CountDownLatch(1);
    dropCollections(mongoClient, latch);
    awaitLatch(latch);
  }

  @Override
  public void tearDown() throws Exception {
    mongoClient.close();
    super.tearDown();
  }

  protected static JsonObject getConfig() {
    final JsonObject config = MongoClientTestBase.getConfig();
    config.put("useObjectId", true);
    return config;
  }

  @Test
  public void testSessionTransactionCommit() {
    final String collection = randomCollection();
    final String collection2 = randomCollection();

    final AtomicReference<String> id1 = new AtomicReference<>();
    final AtomicReference<String> id2 = new AtomicReference<>();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        final JsonObject doc = createDoc();
        final JsonObject doc2 = createDoc();

        session.withTransaction(client ->
            client.insert(collection, doc)
              .compose(insertedId -> {
                assertTrue(ObjectId.isValid(insertedId));
                id1.set(insertedId);
                return client.insert(collection2, doc2);
              })
              .andThen(onSuccess(insertedId -> {
                assertTrue(ObjectId.isValid(insertedId));
                id2.set(insertedId);
              }))
          )
          .eventually(session::close)
          .onComplete(onSuccess(id -> {
            mongoClient.find(collection, JsonObject.of()).onComplete(onSuccess(coll -> {
              assertIdOfFirstRecord(id1.get(), coll);

              mongoClient.find(collection2, JsonObject.of()).onComplete(onSuccess(coll2 -> {
                assertIdOfFirstRecord(id2.get(), coll2);

                testComplete();
              }));
            }));
          }));
      }));

    await();
  }

  @Test
  public void testTwoSequentialTransactions() {
    final String collection = randomCollection();
    final String collection2 = randomCollection();

    final AtomicReference<String> id1 = new AtomicReference<>();
    final AtomicReference<String> id2 = new AtomicReference<>();

    final JsonObject doc = createDoc();
    final JsonObject doc2 = createDoc();

    mongoClient.withTransaction(client -> client.insert(collection, doc).andThen(onSuccess(insertedId -> {
        assertTrue(ObjectId.isValid(insertedId));
        id1.set(insertedId);
      })))
      .compose(v -> mongoClient.withTransaction(client -> client.insert(collection2, doc2).andThen(onSuccess(insertedId -> {
        assertTrue(ObjectId.isValid(insertedId));
        id2.set(insertedId);
      }))))
      .onComplete(onSuccess(id -> {
        mongoClient.find(collection, JsonObject.of()).onComplete(onSuccess(coll -> {
          assertIdOfFirstRecord(id1.get(), coll);

          mongoClient.find(collection2, JsonObject.of()).onComplete(onSuccess(coll2 -> {
            assertIdOfFirstRecord(id2.get(), coll2);

            testComplete();
          }));
        }));
      }));

    await();
  }

  @Test
  public void testSessionReuseForSequentialTransactions() {
    final String collection = randomCollection();
    final String collection2 = randomCollection();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        session.withTransaction(client -> client.insert(collection, createDoc()))
          .compose(id1 -> {
            assertTrue(ObjectId.isValid(id1));
            return session.withTransaction(client -> client.insert(collection2, createDoc()));
          })
          .eventually(session::close)
          .onComplete(onSuccess(id2 -> {
            assertTrue(ObjectId.isValid(id2));

            mongoClient.count(collection, JsonObject.of()).onComplete(onSuccess(count -> {
              assertEquals(1L, count.longValue());

              mongoClient.count(collection2, JsonObject.of()).onComplete(onSuccess(count2 -> {
                assertEquals(1L, count2.longValue());
                testComplete();
              }));
            }));
          }));
      }));

    await();
  }

  @Test
  public void testAbort() {
    final String collection = randomCollection();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        final MongoClient client = session.client();
        session.startTransaction()
          .compose(v -> client.insert(collection, createDoc()))
          .compose(id -> {
            assertTrue(ObjectId.isValid(id));
            return session.abort();
          })
          .eventually(session::close)
          .onComplete(onSuccess(v -> {
            mongoClient.find(collection, JsonObject.of()).onComplete(onSuccess(coll -> {
              assertEquals(0, coll.size());

              testComplete();
            }));
          }));
      }));

    await();
  }

  @Test
  public void testAbortWithError() {
    final String collection = randomCollection();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        final JsonObject doc = createDoc();
        session.withTransaction(client ->
            client.insert(collection, doc)
              .compose(id -> {
                assertTrue(ObjectId.isValid(id));
                return client.updateCollection("wrongcollection", JsonObject.of(),
                  JsonObject.of("$noSuchOperator", JsonObject.of("x", 1)));
              })
          )
          .eventually(session::close)
          .onComplete(onFailure(ex -> {
            assertNotNull(ex);

            mongoClient.find(collection, JsonObject.of()).onComplete(onSuccess(coll -> {
              assertEquals(0, coll.size());

              testComplete();
            }));
          }));
      }));

    await();
  }

  @Test
  public void testWithTransactionCommit() {
    final String collection = randomCollection();
    final String collection2 = randomCollection();

    mongoClient.withTransaction(client -> {
        final JsonObject doc = createDoc();
        final JsonObject doc2 = createDoc();
        return client.insert(collection, doc)
          .compose(id -> {
            assertTrue(ObjectId.isValid(id));
            return client.insert(collection2, doc2);
          });
      })
      .onComplete(onSuccess(id2 -> {
        assertTrue(ObjectId.isValid(id2));
        testComplete();
      }));

    await();
  }

  @Test
  public void testWithTransactionCommitForMultipleInserts() {
    final String collection = randomCollection();
    final String collection2 = randomCollection();
    final String collection3 = randomCollection();

    mongoClient.withTransaction(client ->
        client.insert(collection, createDoc())
          .compose(id -> {
            assertTrue(ObjectId.isValid(id));
            return client.insert(collection2, createDoc());
          })
          .compose(id2 -> {
            assertTrue(ObjectId.isValid(id2));
            return client.insert(collection3, createDoc());
          })
      , new ClientSessionOptions().setDefaultTransactionOptions(
        new TransactionOptions().setMaxCommitTime(100L, TimeUnit.SECONDS)
      ))
      .onComplete(onSuccess(id3 -> {
        assertTrue(ObjectId.isValid(id3));

        mongoClient.count(collection3, JsonObject.of()).onComplete(onSuccess(count -> {
          assertEquals(1L, count.longValue());
          testComplete();
        }));
      }));

    await();
  }

  @Test
  public void testWithTransactionAbortByException() {
    final String collection = randomCollection();

    mongoClient.withTransaction(client ->
        client.insert(collection, createDoc())
          .compose(id -> client.find("wrongcollection",
            JsonObject.of("$notARealOperator", 1)))
      )
      .onComplete(onFailure(ex -> {
        assertTrue(ex instanceof MongoQueryException);

        mongoClient.find(collection, JsonObject.of()).onComplete(onSuccess(coll -> {
          assertEquals(0, coll.size());
          testComplete();
        }));
      }));

    await();
  }

  @Test
  public void testManualStartCommit() {
    final String collection = randomCollection();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        final MongoClient client = session.client();
        session.startTransaction()
          .compose(v -> client.insert(collection, createDoc()))
          .compose(id -> {
            assertTrue(ObjectId.isValid(id));
            return session.commit();
          })
          .eventually(session::close)
          .onComplete(onSuccess(v -> {
            mongoClient.find(collection, JsonObject.of()).onComplete(onSuccess(coll -> {
              assertEquals(1, coll.size());
              testComplete();
            }));
          }));
      }));

    await();
  }

  @Test
  public void testCommitOnClosedSession() {
    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        session.close()
          .onComplete(onSuccess(v -> {
            session.commit()
              .onComplete(onFailure(err -> {
                assertTrue(err instanceof IllegalStateException);
                assertTrue(err.getMessage().contains("closed"));
                testComplete();
              }));
          }));
      }));

    await();
  }

  @Test
  public void testCommitWithoutTransaction() {
    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        session.commit()
          .onComplete(onFailure(err -> {
            assertTrue(err instanceof IllegalStateException);
            assertTrue(err.getMessage().contains("not in transaction"));
            session.close().onComplete(onSuccess(v -> testComplete()));
          }));
      }));

    await();
  }

  @Test
  public void testDoubleStart() {
    mongoClient.startSession()
      .onComplete(onSuccess(session -> session.startTransaction()
        .onComplete(onSuccess(v -> session.startTransaction()
          .onComplete(onFailure(err -> {
            assertTrue(err instanceof IllegalStateException);
            assertTrue(err.getMessage().contains("already in transaction"));
            session.abort().onComplete(onSuccess(v2 ->
              session.close().onComplete(onSuccess(v3 -> testComplete()))
            ));
          }))
        ))
      ));

    await();
  }

  @Test
  public void testWithTransactionOnClosedSession() {
    final String collection = randomCollection();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        session.close()
          .onComplete(onSuccess(v -> session.withTransaction(client ->
            client.insert(collection, createDoc())
          ).onComplete(onFailure(err -> {
            assertTrue(err instanceof IllegalStateException);
            assertTrue(err.getMessage().contains("closed"));
            testComplete();
          }))));
      }));

    await();
  }

  @Test
  public void testWithTransactionWhileManualTransactionActive() {
    final String collection = randomCollection();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> session.startTransaction()
        .onComplete(onSuccess(v -> session.withTransaction(client ->
          client.insert(collection, createDoc())
        ).onComplete(onFailure(err -> {
          assertTrue(err instanceof IllegalStateException);
          assertTrue(err.getMessage().contains("already active"));
          session.abort().onComplete(onSuccess(v2 ->
            session.close().onComplete(onSuccess(v3 -> testComplete()))
          ));
        }))))));

    await();
  }

  @Test
  public void testGridFsOnSessionClientPrevented() {
    mongoClient.withTransaction(client ->
      client.createDefaultGridFsBucketService().compose(gridFs ->
        Future.failedFuture("Should not reach here"))
    ).onComplete(onFailure(err -> {
      assertTrue(err instanceof IllegalStateException);
      assertTrue(err.getMessage().contains("GridFS"));
      testComplete();
    }));

    await();
  }

  @Test
  public void testStartSessionWithInvalidOptionsFailsFuture() {
    final ClientSessionOptions options = new ClientSessionOptions()
      .setDefaultTransactionOptions(new TransactionOptions().setReadConcernLevel("invalid"));

    mongoClient.startSession(options).onComplete(onFailure(err -> {
      assertTrue(err instanceof IllegalArgumentException);
      testComplete();
    }));

    await();
  }

  @Test
  public void testNestedSessionPrevented() {
    mongoClient.withTransaction(client ->
      client.startSession().compose(nestedSession ->
        Future.failedFuture("Should not reach here"))
    ).onComplete(onFailure(err -> {
      assertTrue(err instanceof IllegalStateException);
      assertTrue(err.getMessage().contains("nested session"));
      testComplete();
    }));

    await();
  }

  @Test
  public void testFindOneInsideTransaction() {
    final String collection = randomCollection();
    final JsonObject doc = createDoc();

    mongoClient.withTransaction(client ->
      client.insert(collection, doc)
        .compose(id -> client.findOne(collection, JsonObject.of("_id", id), null)
          .map(found -> {
            assertNotNull(found);
            assertEquals("bar", found.getString("foo"));
            return id;
          }))
    ).onComplete(onSuccess(id -> {
      assertTrue(ObjectId.isValid(id));
      testComplete();
    }));

    await();
  }

  @Test
  public void testUncommittedWriteNotVisibleOutsideTransaction() {
    final String collection = randomCollection();

    mongoClient.startSession()
      .onComplete(onSuccess(session -> {
        final JsonObject doc = createDoc();
        session.withTransaction(client ->
            client.insert(collection, doc)
              .compose(id -> {
                // Read from OUTSIDE the transaction — should not see the uncommitted insert
                return mongoClient.findOne(collection, JsonObject.of("_id", id), null)
                  .map(found -> {
                    assertNull(found);
                    return id;
                  });
              })
          )
          .eventually(session::close)
          .onComplete(onSuccess(id -> {
            // After commit, the doc should now be visible outside the transaction
            mongoClient.findOne(collection, JsonObject.of("_id", id), null)
              .onComplete(onSuccess(found -> {
                assertNotNull(found);
                assertEquals("bar", found.getString("foo"));
                testComplete();
              }));
          }));
      }));

    await();
  }

  @Test
  public void testCountInsideTransaction() {
    final String collection = randomCollection();

    mongoClient.withTransaction(client ->
      client.insert(collection, createDoc())
        .compose(id -> client.count(collection, JsonObject.of()))
        .map(count -> {
          assertEquals(1L, count.longValue());
          return count;
        })
    ).onComplete(onSuccess(count -> {
      assertEquals(1L, count.longValue());
      testComplete();
    }));

    await();
  }

  @Test
  public void testTransientErrorRetried() {
    final String collection = randomCollection();
    final AtomicInteger attempts = new AtomicInteger();

    mongoClient.insert(collection, createDoc())
      .onComplete(onSuccess(id -> {
        final JsonObject byId = JsonObject.of("_id", id);

        mongoClient.startSession()
          .onComplete(onSuccess(blocker -> {
            blocker.startTransaction()
              .compose(v -> blocker.client().updateCollection(collection, byId,
                JsonObject.of("$set", JsonObject.of("a", 1))))
              .onComplete(onSuccess(blocked -> {
                // The blocker holds a write lock on the doc: the transaction below hits a write
                // conflict with the TransientTransactionError label and retries until the commit
                vertx.setTimer(500, t -> blocker.commit());

                mongoClient.withTransaction(client -> {
                    attempts.incrementAndGet();
                    return client.updateCollection(collection, byId, JsonObject.of("$set", JsonObject.of("b", 2)));
                  })
                  .compose(res -> blocker.close())
                  .onComplete(onSuccess(v -> {
                    assertTrue(attempts.get() > 1);
                    mongoClient.findOne(collection, byId, null).onComplete(onSuccess(found -> {
                      assertEquals(1, found.getInteger("a").intValue());
                      assertEquals(2, found.getInteger("b").intValue());
                      testComplete();
                    }));
                  }));
              }));
          }));
      }));

    await();
  }

  @Test
  public void testCustomWriteConcernNameReachesServer() {
    final String collection = randomCollection();
    final TransactionOptions options = new TransactionOptions().setWriteConcern("noSuchTag");

    mongoClient.startSession()
      .compose(session -> session.withTransaction(client -> client.insert(collection, createDoc()), options)
        .eventually(session::close))
      .onComplete(onFailure(err -> {
        // UnknownReplWriteConcern: the name reached the server (which still applies the commit)
        assertTrue(err instanceof MongoException);
        assertEquals(79, ((MongoException) err).getCode());
        testComplete();
      }));

    await();
  }

  @Test
  public void testUndeployClosesSessionStartedInVerticle() {
    final String collection = randomCollection();
    final AtomicReference<MongoSession> sessionRef = new AtomicReference<>();
    final AtomicReference<String> idRef = new AtomicReference<>();

    // the client is created outside the verticle, the session inside it
    mongoClient.createCollection(collection).compose(c -> vertx.deployVerticle(new VerticleBase() {
        @Override
        public Future<?> start() {
          return mongoClient.startSession()
            .compose(session -> {
              sessionRef.set(session);
              return session.startTransaction().compose(v -> session.client().insert(collection, createDoc()));
            })
            .onSuccess(idRef::set);
        }
      }))
      .compose(vertx::undeploy)
      .compose(v -> sessionRef.get().commit())
      .onComplete(onFailure(err -> {
        assertTrue(err instanceof IllegalStateException);
        assertEquals("Session is closed", err.getMessage());
        final long start = System.nanoTime();
        // on an existing collection the insert blocks while the transaction is still open
        mongoClient.insert(collection, JsonObject.of("_id", idRef.get(), "foo", "outside"))
          .compose(id -> mongoClient.find(collection, JsonObject.of()))
          .onComplete(onSuccess(docs -> {
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
            assertEquals(1, docs.size());
            assertEquals("outside", docs.get(0).getString("foo"));
            testComplete();
          }));
      }));

    await();
  }

  @Test
  public void testClientCloseAbortsOpenTransaction() {
    final String collection = randomCollection();
    final MongoClient other = MongoClient.create(vertx, getConfig());

    mongoClient.createCollection(collection)
      .compose(c -> other.startSession())
      .compose(session -> session.startTransaction().compose(v -> session.client().insert(collection, createDoc())))
      // the session is left open
      .compose(id -> other.close().map(id))
      .onComplete(onSuccess(id -> {
        final long start = System.nanoTime();
        // on an existing collection the insert blocks while the transaction is still open
        mongoClient.insert(collection, JsonObject.of("_id", id, "foo", "outside"))
          .compose(inserted -> mongoClient.find(collection, JsonObject.of()))
          .onComplete(onSuccess(docs -> {
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
            assertEquals(1, docs.size());
            assertEquals("outside", docs.get(0).getString("foo"));
            testComplete();
          }));
      }));

    await();
  }

  private void assertIdOfFirstRecord(String id, List<JsonObject> coll) {
    assertEquals(1, coll.size());
    final JsonObject actual = coll.get(0);
    assertTrue(actual.containsKey("_id"));
    assertTrue(actual.getValue("_id") instanceof String);
    assertEquals(id, actual.getString("_id"));
  }

}
