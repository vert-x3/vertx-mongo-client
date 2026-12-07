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

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.WriteConcern;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.client.model.*;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.model.changestream.FullDocument;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.InsertOneResult;
import com.mongodb.client.result.UpdateResult;
import com.mongodb.connection.ClusterType;
import com.mongodb.reactivestreams.client.*;
import com.mongodb.reactivestreams.client.gridfs.GridFSBucket;
import com.mongodb.reactivestreams.client.gridfs.GridFSBuckets;
import io.vertx.codegen.annotations.GenIgnore;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.*;
import io.vertx.core.internal.CloseableResource;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.PromiseInternal;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.streams.ReadStream;
import io.vertx.ext.mongo.BulkWriteOptions;
import io.vertx.ext.mongo.CountOptions;
import io.vertx.ext.mongo.CreateCollectionOptions;
import io.vertx.ext.mongo.IndexModel;
import io.vertx.ext.mongo.IndexOptions;
import io.vertx.ext.mongo.MongoClient;
import io.vertx.ext.mongo.RenameCollectionOptions;
import io.vertx.ext.mongo.UpdateOptions;
import io.vertx.ext.mongo.*;
import io.vertx.ext.mongo.impl.codec.json.JsonObjectCodec;
import io.vertx.ext.mongo.impl.config.MongoClientOptionsParser;
import org.bson.BsonDocument;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.reactivestreams.Publisher;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static io.vertx.ext.mongo.impl.Utils.ID_FIELD;
import static java.util.Objects.requireNonNull;

/**
 * The implementation of the {@link io.vertx.ext.mongo.MongoClient}. This implementation is based on the async driver
 * provided by Mongo.
 *
 * @author <a href="http://tfox.org">Tim Fox</a>
 */
public class MongoClientImpl implements io.vertx.ext.mongo.MongoClient {
  private static final UpdateOptions DEFAULT_UPDATE_OPTIONS = new UpdateOptions();
  private static final FindOptions DEFAULT_FIND_OPTIONS = new FindOptions();
  private static final AggregateOptions DEFAULT_AGGREGATE_OPTIONS = new AggregateOptions();
  private static final BulkWriteOptions DEFAULT_BULK_WRITE_OPTIONS = new BulkWriteOptions();

  private static final String DS_LOCAL_MAP_NAME = "__vertx.MongoClient.datasources";
  public static final String COLLECTION_CANNOT_BE_NULL = "collection cannot be null";
  public static final String QUERY_CANNOT_BE_NULL = "query cannot be null";
  public static final String FIELD_NAME_CANNOT_BE_NULL = "fieldName cannot be null";
  public static final String UPDATE_CANNOT_BE_NULL = "update cannot be null";
  public static final String OPTIONS_CANNOT_BE_NULL = "options cannot be null";
  public static final String PIPELINE_CANNOT_BE_NULL = "pipeline cannot be null";
  public static final String FIND_OPTIONS_CANNOT_BE_NULL = "find options cannot be null";

  private final VertxInternal vertx;
  protected com.mongodb.reactivestreams.client.MongoClient mongo;

  private final CloseableResource<MongoHolder> holder;
  private final boolean useObjectId;

  protected ClientSession clientSession;

  // the open sessions started by this client, closed before the driver client
  private final Set<MongoSessionImpl> sessions = ConcurrentHashMap.newKeySet();
  private volatile boolean closed;

  public MongoClientImpl(Vertx vertx, JsonObject config, String dataSourceName) {
    Objects.requireNonNull(vertx);
    Objects.requireNonNull(config);
    Objects.requireNonNull(dataSourceName);

    this.vertx = (VertxInternal) vertx;
    this.holder = registerHolder(config, dataSourceName);
    this.mongo = holder.get().mongo(vertx);
    this.useObjectId = config.getBoolean("useObjectId", false);
  }

  public MongoClientImpl(Vertx vertx, JsonObject config, String dataSourceName, MongoClientSettings settings) {
    Objects.requireNonNull(vertx);
    Objects.requireNonNull(config);
    Objects.requireNonNull(dataSourceName);
    Objects.requireNonNull(settings);

    this.vertx = (VertxInternal) vertx;
    this.holder = registerHolder(config, dataSourceName);
    this.mongo = holder.get().mongo(vertx, settings);
    this.useObjectId = config.getBoolean("useObjectId", false);
  }

  private MongoClientImpl(VertxInternal vertxInternal, CloseableResource<MongoHolder> holder, boolean useObjectId, ClientSession clientSession) {
    this.vertx = vertxInternal;
    this.holder = holder;
    this.useObjectId = useObjectId;
    this.clientSession = clientSession;
  }

  /**
   * Gets the shared driver client and registers it on the current context.
   */
  private CloseableResource<MongoHolder> registerHolder(JsonObject config, String dataSourceName) {
    CloseableResource<MongoHolder> resource = vertx.createSharedResource(DS_LOCAL_MAP_NAME, dataSourceName, () -> new MongoHolder(config));
    return vertx.getOrCreateContext().registerResource(closingSessionsFirst(resource));
  }

  @GenIgnore
  public static <T> DistinctPublisher<T> setDistinctOptions(DistinctPublisher<T> distinctPublisher, DistinctOptions distinctOptions) {
    if (distinctOptions != null && distinctOptions.getCollation() != null) {
      distinctPublisher.collation(distinctOptions.getCollation().toMongoDriverObject());
    }
    return distinctPublisher;
  }

  @Override
  public Future<Void> close() {
    if (clientSession != null) {
      // Session-scoped client: don't touch the shared holder
      return vertx.getOrCreateContext().succeededFuture();
    }
    Promise<Void> promise = vertx.promise();
    holder.close().onComplete(promise);
    return promise.future();
  }

  /**
   * Wraps the driver client resource so that the open sessions of this client are closed, and their
   * transactions aborted, before the driver client is released.
   */
  private CloseableResource<MongoHolder> closingSessionsFirst(CloseableResource<MongoHolder> resource) {
    return new CloseableResource<>() {
      @Override
      public MongoHolder get() {
        return resource.get();
      }

      @Override
      public Future<Void> shutdown(Duration timeout) {
        closed = true;
        List<Future<Void>> closing = new ArrayList<>();
        for (MongoSessionImpl session : sessions) {
          closing.add(session.close());
        }
        return Future.join(closing).transform(ar -> resource.shutdown(timeout));
      }
    };
  }

  @Override
  public Future<@Nullable String> save(String collection, JsonObject document) {
    return saveWithOptions(collection, document, null);
  }

  @Override
  public Future<@Nullable String> saveWithOptions(String collection, JsonObject document, @Nullable WriteOption writeOption) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(document, "document cannot be null");

    MongoCollection<JsonObject> coll = getCollection(collection, writeOption);
    Object id = document.getValue(ID_FIELD);

    if (id == null) {
      Promise<Void> promise = vertx.promise();
      Publisher<InsertOneResult> publisher = (clientSession != null) ? coll.insertOne(clientSession, document) : coll.insertOne(document);
      publisher.subscribe(new CompletionSubscriber<>(promise));
      return promise.future().map(v -> useObjectId ? document.getJsonObject(ID_FIELD).getString(JsonObjectCodec.OID_FIELD) : document.getString(ID_FIELD));
    }

    JsonObject filter = new JsonObject();
    JsonObject encodedDocument = encodeKeyWhenUseObjectId(document);
    filter.put(ID_FIELD, encodedDocument.getValue(ID_FIELD));

    ReplaceOptions replaceOptions = new ReplaceOptions().upsert(true);

    Publisher<UpdateResult> publisher = (clientSession != null)
      ? coll.replaceOne(clientSession, wrap(filter), encodedDocument, replaceOptions)
      : coll.replaceOne(wrap(filter), encodedDocument, replaceOptions);

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future().mapEmpty();
  }

  @Override
  public Future<@Nullable String> insert(String collection, JsonObject document) {
    return insertWithOptions(collection, document, null);
  }

  @Override
  public Future<@Nullable String> insertWithOptions(String collection, JsonObject document, @Nullable WriteOption writeOption) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(document, "document cannot be null");

    JsonObject encodedDocument = encodeKeyWhenUseObjectId(document);
    boolean hasCustomId = document.containsKey(ID_FIELD);

    MongoCollection<JsonObject> coll = getCollection(collection, writeOption);
    Publisher<InsertOneResult> publisher = (clientSession != null) ?
      coll.insertOne(clientSession, encodedDocument) : coll.insertOne(encodedDocument);

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future().map(v -> hasCustomId ? null : decodeKeyWhenUseObjectId(encodedDocument).getString(ID_FIELD));
  }

  @Override
  public Future<@Nullable MongoClientUpdateResult> updateCollection(String collection, JsonObject query, JsonObject update) {
    return updateCollectionWithOptions(collection, query, update, DEFAULT_UPDATE_OPTIONS);
  }

  @Override
  public Future<@Nullable MongoClientUpdateResult> updateCollection(String collection, JsonObject query, JsonArray update) {
    return updateCollectionWithOptions(collection, query, update, DEFAULT_UPDATE_OPTIONS);
  }

  @Override
  public Future<@Nullable MongoClientUpdateResult> updateCollectionWithOptions(String collection, JsonObject query, JsonObject update, UpdateOptions options) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);
    requireNonNull(update, UPDATE_CANNOT_BE_NULL);
    requireNonNull(options, OPTIONS_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection, options.getWriteOption());
    Bson bquery = wrap(deepEncodeKeyWhenUseObjectId(query));
    Bson bupdate = wrap(encodeKeyWhenUseObjectId(generateIdIfNeeded(query, update, options)));

    com.mongodb.client.model.UpdateOptions updateOptions = new com.mongodb.client.model.UpdateOptions().upsert(options.isUpsert());
    JsonArray arrayFilters = options.getArrayFilters();
    if (arrayFilters != null && !arrayFilters.isEmpty()) {
      List<Bson> bArrayFilters = new ArrayList<>(arrayFilters.size());
      for (int i = 0; i < arrayFilters.size(); i++) {
        bArrayFilters.add(wrap(arrayFilters.getJsonObject(i)));
      }
      updateOptions.arrayFilters(bArrayFilters);
    }
    if (options.getHint() != null) {
      updateOptions.hint(wrap(options.getHint()));
    }
    if (options.getHintString() != null && !options.getHintString().isEmpty()) {
      updateOptions.hintString(options.getHintString());
    }
    if (options.getCollation() != null) {
      updateOptions.collation(options.getCollation().toMongoDriverObject());
    }

    Publisher<UpdateResult> publisher = update(options.isMulti(), coll, bquery, bupdate, updateOptions);

    Promise<UpdateResult> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().map(Utils::toMongoClientUpdateResult);
  }

  private Publisher<UpdateResult> update(final boolean isMulti, MongoCollection<JsonObject> coll, Bson bquery, Bson bupdate, com.mongodb.client.model.UpdateOptions updateOptions) {
    if (isMulti) {
      return (clientSession != null) ? coll.updateMany(clientSession, bquery, bupdate, updateOptions) : coll.updateMany(bquery, bupdate, updateOptions);
    } else {
      return (clientSession != null) ? coll.updateOne(clientSession, bquery, bupdate, updateOptions) : coll.updateOne(bquery, bupdate, updateOptions);
    }
  }

  @Override
  public Future<@Nullable MongoClientUpdateResult> updateCollectionWithOptions(String collection, JsonObject query, JsonArray pipeline, UpdateOptions options) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);
    requireNonNull(pipeline, PIPELINE_CANNOT_BE_NULL);
    requireNonNull(options, OPTIONS_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection, options.getWriteOption());
    Bson bquery = wrap(deepEncodeKeyWhenUseObjectId(query));
    List<Bson> bpipeline = new ArrayList<>(pipeline.size());
    for (int i=0 ; i<pipeline.size() ; i++) {
      bpipeline.add(wrap(pipeline.getJsonObject(i)));
    }

    com.mongodb.client.model.UpdateOptions updateOptions = new com.mongodb.client.model.UpdateOptions().upsert(options.isUpsert());
    JsonArray arrayFilters = options.getArrayFilters();
    if (arrayFilters != null && !arrayFilters.isEmpty()) {
      List<Bson> bArrayFilters = new ArrayList<>(arrayFilters.size());
      for (int i = 0; i < arrayFilters.size(); i++) {
        bArrayFilters.add(wrap(arrayFilters.getJsonObject(i)));
      }
      updateOptions.arrayFilters(bArrayFilters);
    }
    if (options.getHint() != null) {
      updateOptions.hint(wrap(options.getHint()));
    }
    if (options.getHintString() != null && !options.getHintString().isEmpty()) {
      updateOptions.hintString(options.getHintString());
    }
    if (options.getCollation() != null) {
      updateOptions.collation(options.getCollation().toMongoDriverObject());
    }

    Publisher<UpdateResult> publisher = (clientSession != null)
      ? coll.updateMany(clientSession, bquery, bpipeline, updateOptions)
      : coll.updateMany(bquery, bpipeline, updateOptions);

    Promise<UpdateResult> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().map(Utils::toMongoClientUpdateResult);
  }

  private JsonObject generateIdIfNeeded(JsonObject query, JsonObject update, UpdateOptions options) {
    if (options.isUpsert() && !update.containsKey(ID_FIELD) && !useObjectId) {
      JsonObject setId = update.getJsonObject("$setOnInsert", new JsonObject());
      String id;

      //This seems odd, but if you filter based on _id, mongo expects the generated _id to match
      if (query.containsKey(ID_FIELD)) {
        id = query.getString(ID_FIELD);
      } else {
        id = JsonObjectCodec.generateHexObjectId();
      }
      setId.put(ID_FIELD, id);
      update.put("$setOnInsert", setId);
    }
    return update;
  }

  @Override
  public Future<@Nullable MongoClientUpdateResult> replaceDocuments(String collection, JsonObject query, JsonObject replace) {
    return replaceDocumentsWithOptions(collection, query, replace, DEFAULT_UPDATE_OPTIONS);
  }

  @Override
  public Future<@Nullable MongoClientUpdateResult> replaceDocumentsWithOptions(String collection, JsonObject query, JsonObject replace, UpdateOptions options) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);
    requireNonNull(replace, UPDATE_CANNOT_BE_NULL);
    requireNonNull(options, OPTIONS_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection, options.getWriteOption());
    Bson bquery = wrap(deepEncodeKeyWhenUseObjectId(query));
    com.mongodb.client.model.ReplaceOptions replaceOptions = new com.mongodb.client.model.ReplaceOptions().upsert(options.isUpsert());
    if (options.getHint() != null) {
      replaceOptions.hint(wrap(options.getHint()));
    }
    if (options.getHintString() != null && !options.getHintString().isEmpty()) {
      replaceOptions.hintString(options.getHintString());
    }
    if (options.getCollation() != null) {
      replaceOptions.collation(options.getCollation().toMongoDriverObject());
    }
    Publisher<UpdateResult> publisher = (clientSession != null)
      ? coll.replaceOne(clientSession, bquery, encodeKeyWhenUseObjectId(replace), replaceOptions)
      : coll.replaceOne(bquery, encodeKeyWhenUseObjectId(replace), replaceOptions);

    Promise<UpdateResult> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().map(Utils::toMongoClientUpdateResult);
  }

  @Override
  public Future<List<JsonObject>> find(String collection, JsonObject query) {
    return findWithOptions(collection, query, DEFAULT_FIND_OPTIONS);
  }

  @Override
  public Future<List<JsonObject>> findWithOptions(String collection, JsonObject query, FindOptions options) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);

    Promise<List<JsonObject>> promise = vertx.promise();
    doFind(collection, deepEncodeKeyWhenUseObjectId(query), options)
      .subscribe(new MappingAndBufferingSubscriber<>(this::decodeKeyWhenUseObjectId, promise));
    return promise.future();
  }

  @Override
  public ReadStream<JsonObject> findBatch(String collection, JsonObject query) {
    return findBatchWithOptions(collection, query, DEFAULT_FIND_OPTIONS);
  }

  @Override
  public ReadStream<JsonObject> findBatchWithOptions(String collection, JsonObject query, FindOptions options) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);
    FindPublisher<JsonObject> view = doFind(collection, query, options);
    return new PublisherAdapter<>(vertx.getOrCreateContext(), view, options.getBatchSize());
  }

  @Override
  public Future<@Nullable JsonObject> findOne(String collection, JsonObject query, @Nullable JsonObject fields) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);

    JsonObject encodedQuery = deepEncodeKeyWhenUseObjectId(query);

    Bson bquery = wrap(encodedQuery);
    Bson bfields = wrap(fields);
    MongoCollection<JsonObject> coll = getCollection(collection);
    FindPublisher<JsonObject> find = (clientSession != null)
      ? coll.find(clientSession, bquery)
      : coll.find(bquery);

    Promise<JsonObject> promise = vertx.promise();
    find.projection(bfields).first().subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().map(object -> object == null ? null : decodeKeyWhenUseObjectId(object));
  }

  @Override
  public Future<@Nullable JsonObject> findOneAndUpdate(String collection, JsonObject query, JsonObject update) {
    return findOneAndUpdateWithOptions(collection, query, update, DEFAULT_FIND_OPTIONS, DEFAULT_UPDATE_OPTIONS);
  }

  @Override
  public Future<@Nullable JsonObject> findOneAndUpdateWithOptions(String collection, JsonObject query, JsonObject update, FindOptions findOptions, UpdateOptions updateOptions) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);
    requireNonNull(update, UPDATE_CANNOT_BE_NULL);
    requireNonNull(findOptions, FIND_OPTIONS_CANNOT_BE_NULL);
    requireNonNull(updateOptions, "update options cannot be null");

    JsonObject encodedQuery = deepEncodeKeyWhenUseObjectId(query);

    Bson bquery = wrap(encodedQuery);
    Bson bupdate = wrap(update);
    FindOneAndUpdateOptions foauOptions = new FindOneAndUpdateOptions();
    foauOptions.sort(wrap(findOptions.getSort()));
    foauOptions.projection(wrap(findOptions.getFields()));
    foauOptions.upsert(updateOptions.isUpsert());
    foauOptions.returnDocument(updateOptions.isReturningNewDocument() ? ReturnDocument.AFTER : ReturnDocument.BEFORE);
    JsonArray arrayFilters = updateOptions.getArrayFilters();
    if (arrayFilters != null && !arrayFilters.isEmpty()) {
      List<Bson> bArrayFilters = new ArrayList<>(arrayFilters.size());
      for (int i = 0; i < arrayFilters.size(); i++) {
        bArrayFilters.add(wrap(arrayFilters.getJsonObject(i)));
      }
      foauOptions.arrayFilters(bArrayFilters);
    }
    if (findOptions.getHint() != null) {
      foauOptions.hint(wrap(findOptions.getHint()));
    }
    if (findOptions.getHintString() != null && !findOptions.getHintString().isEmpty()) {
      foauOptions.hintString(findOptions.getHintString());
    }
    if (updateOptions.getHint() != null) {
      foauOptions.hint(wrap(updateOptions.getHint()));
    }
    if (updateOptions.getHintString() != null && !updateOptions.getHintString().isEmpty()) {
      foauOptions.hintString(updateOptions.getHintString());
    }
    if(findOptions.getCollation() != null) {
      foauOptions.collation(findOptions.getCollation().toMongoDriverObject());
    }
    if(updateOptions.getCollation() != null) {
      foauOptions.collation(updateOptions.getCollation().toMongoDriverObject());
    }

    MongoCollection<JsonObject> coll = getCollection(collection);
    Publisher<JsonObject> publisher = (clientSession != null)
      ? coll.findOneAndUpdate(clientSession, bquery, bupdate, foauOptions)
      : coll.findOneAndUpdate(bquery, bupdate, foauOptions);

    Promise<JsonObject> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<@Nullable JsonObject> findOneAndReplace(String collection, JsonObject query, JsonObject replace) {
    return findOneAndReplaceWithOptions(collection, query, replace, DEFAULT_FIND_OPTIONS, DEFAULT_UPDATE_OPTIONS);
  }

  @Override
  public Future<@Nullable JsonObject> findOneAndReplaceWithOptions(String collection, JsonObject query, JsonObject replace, FindOptions findOptions, UpdateOptions updateOptions) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);
    requireNonNull(findOptions, FIND_OPTIONS_CANNOT_BE_NULL);
    requireNonNull(updateOptions, "update options cannot be null");

    JsonObject encodedQuery = deepEncodeKeyWhenUseObjectId(query);

    Bson bquery = wrap(encodedQuery);
    FindOneAndReplaceOptions foarOptions = new FindOneAndReplaceOptions();
    foarOptions.sort(wrap(findOptions.getSort()));
    foarOptions.projection(wrap(findOptions.getFields()));
    foarOptions.upsert(updateOptions.isUpsert());
    foarOptions.returnDocument(updateOptions.isReturningNewDocument() ? ReturnDocument.AFTER : ReturnDocument.BEFORE);
    if (findOptions.getHint() != null) {
      foarOptions.hint(wrap(findOptions.getHint()));
    }
    if (findOptions.getHintString() != null && !findOptions.getHintString().isEmpty()) {
      foarOptions.hintString(findOptions.getHintString());
    }
    if (updateOptions.getHint() != null) {
      foarOptions.hint(wrap(updateOptions.getHint()));
    }
    if (updateOptions.getHintString() != null && !updateOptions.getHintString().isEmpty()) {
      foarOptions.hintString(updateOptions.getHintString());
    }
    if(findOptions.getCollation() != null) {
      foarOptions.collation(findOptions.getCollation().toMongoDriverObject());
    }

    MongoCollection<JsonObject> coll = getCollection(collection);
    Publisher<JsonObject> publisher = (clientSession != null)
      ? coll.findOneAndReplace(clientSession, bquery, replace, foarOptions)
      : coll.findOneAndReplace(bquery, replace, foarOptions);

    Promise<JsonObject> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<@Nullable JsonObject> findOneAndDelete(String collection, JsonObject query) {
    return findOneAndDeleteWithOptions(collection, query, DEFAULT_FIND_OPTIONS);
  }

  @Override
  public Future<@Nullable JsonObject> findOneAndDeleteWithOptions(String collection, JsonObject query, FindOptions findOptions) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);
    requireNonNull(findOptions, FIND_OPTIONS_CANNOT_BE_NULL);

    JsonObject encodedQuery = deepEncodeKeyWhenUseObjectId(query);

    Bson bquery = wrap(encodedQuery);
    FindOneAndDeleteOptions foadOptions = new FindOneAndDeleteOptions();
    foadOptions.sort(wrap(findOptions.getSort()));
    foadOptions.projection(wrap(findOptions.getFields()));

    if (findOptions.getHint() != null) {
      foadOptions.hint(wrap(findOptions.getHint()));
    }
    if (findOptions.getHintString() != null && !findOptions.getHintString().isEmpty()) {
      foadOptions.hintString(findOptions.getHintString());
    }

    if(findOptions.getCollation() != null) {
      foadOptions.collation(findOptions.getCollation().toMongoDriverObject());
    }

    MongoCollection<JsonObject> coll = getCollection(collection);
    Publisher<JsonObject> publisher = (clientSession != null)
      ? coll.findOneAndDelete(clientSession, bquery, foadOptions)
      : coll.findOneAndDelete(bquery, foadOptions);

    Promise<JsonObject> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<Long> count(String collection, JsonObject query) {
    return countWithOptions(collection, query, null);
  }

  @Override
  public Future<Long> countWithOptions(String collection, JsonObject query, CountOptions countOptions) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);

    Bson bquery = wrap(deepEncodeKeyWhenUseObjectId(query));
    MongoCollection<JsonObject> coll = getCollection(collection);
    Publisher<Long> countPublisher = getCountPublisher(countOptions, coll, bquery);

    Promise<Long> promise = vertx.promise();
    countPublisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future();
  }

  private Publisher<Long> getCountPublisher(CountOptions countOptions, MongoCollection<JsonObject> coll, Bson bquery) {
    if (clientSession != null) {
      return countOptions != null
        ? coll.countDocuments(clientSession, bquery, countOptions.toMongoDriverObject())
        : coll.countDocuments(clientSession, bquery);
    } else {
      return countOptions != null
        ? coll.countDocuments(bquery, countOptions.toMongoDriverObject())
        : coll.countDocuments(bquery);
    }
  }

  @Override
  public Future<@Nullable MongoClientDeleteResult> removeDocuments(String collection, JsonObject query) {
    return removeDocumentsWithOptions(collection, query, null);
  }

  @Override
  public Future<@Nullable MongoClientDeleteResult> removeDocumentsWithOptions(String collection, JsonObject query, @Nullable WriteOption writeOption) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection, writeOption);
    Bson bquery = wrap(deepEncodeKeyWhenUseObjectId(query));
    Publisher<DeleteResult> publisher = (clientSession != null)
      ? coll.deleteMany(clientSession, bquery)
      : coll.deleteMany(bquery);

    Promise<DeleteResult> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().map(Utils::toMongoClientDeleteResult);
  }

  @Override
  public Future<@Nullable MongoClientDeleteResult> removeDocument(String collection, JsonObject query) {
    return removeDocumentWithOptions(collection, query, null);
  }

  @Override
  public Future<@Nullable MongoClientDeleteResult> removeDocumentWithOptions(String collection, JsonObject query, @Nullable WriteOption writeOption) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection, writeOption);
    Bson bquery = wrap(deepEncodeKeyWhenUseObjectId(query));
    Publisher<DeleteResult> publisher = (clientSession != null) ? coll.deleteOne(clientSession, bquery) : coll.deleteOne(bquery);

    Promise<DeleteResult> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().map(Utils::toMongoClientDeleteResult);
  }

  @Override
  public Future<@Nullable MongoClientBulkWriteResult> bulkWrite(String collection, List<BulkOperation> operations) {
    return bulkWriteWithOptions(collection, operations, DEFAULT_BULK_WRITE_OPTIONS);
  }

  @Override
  public Future<@Nullable MongoClientBulkWriteResult> bulkWriteWithOptions(String collection, List<BulkOperation> operations, BulkWriteOptions bulkWriteOptions) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(operations, "operations cannot be null");
    requireNonNull(bulkWriteOptions, "bulkWriteOptions cannot be null");
    MongoCollection<JsonObject> coll = getCollection(collection, bulkWriteOptions.getWriteOption());
    List<WriteModel<JsonObject>> bulkOperations = convertBulkOperations(operations);
    com.mongodb.client.model.BulkWriteOptions options = new com.mongodb.client.model.BulkWriteOptions().ordered(bulkWriteOptions.isOrdered());
    Publisher<BulkWriteResult> publisher = (clientSession != null) ? coll.bulkWrite(clientSession, bulkOperations, options) : coll.bulkWrite(bulkOperations, options);

    Promise<BulkWriteResult> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().map(Utils::toMongoClientBulkWriteResult);
  }

  private List<WriteModel<JsonObject>> convertBulkOperations(List<BulkOperation> operations) {
    List<WriteModel<JsonObject>> result = new ArrayList<>(operations.size());
    for (BulkOperation bulkOperation : operations) {
      switch (bulkOperation.getType()) {
        case DELETE:
          Bson bsonFilter = toBson(deepEncodeKeyWhenUseObjectId(bulkOperation.getFilter()));
          DeleteOptions deleteOptions = new DeleteOptions();
          if (bulkOperation.getHint() != null) {
            deleteOptions.hint(toBson(bulkOperation.getHint()));
          }
          if (bulkOperation.getHintString() != null && !bulkOperation.getHintString().isEmpty()) {
            deleteOptions.hintString(bulkOperation.getHintString());
          }
          if (bulkOperation.getCollation() != null) {
            deleteOptions.collation(bulkOperation.getCollation().toMongoDriverObject());
          }
          if (bulkOperation.isMulti()) {
            result.add(new DeleteManyModel<>(bsonFilter, deleteOptions));
          } else {
            result.add(new DeleteOneModel<>(bsonFilter, deleteOptions));
          }
          break;
        case INSERT:
          result.add(new InsertOneModel<>(encodeKeyWhenUseObjectId(bulkOperation.getDocument())));
          break;
        case REPLACE:
          ReplaceOptions replaceOptions = new ReplaceOptions();
          if (bulkOperation.getCollation() != null) {
            replaceOptions.collation(bulkOperation.getCollation().toMongoDriverObject());
          }
          if (bulkOperation.getHint() != null) {
            replaceOptions.hint(toBson(bulkOperation.getHint()));
          }
          if (bulkOperation.getHintString() != null && !bulkOperation.getHintString().isEmpty()) {
            replaceOptions.hintString(bulkOperation.getHintString());
          }
          result.add(new ReplaceOneModel<>(toBson(deepEncodeKeyWhenUseObjectId(bulkOperation.getFilter())), bulkOperation.getDocument(),
            replaceOptions.upsert(bulkOperation.isUpsert())));
          break;
        case UPDATE:
          Bson filter = toBson(deepEncodeKeyWhenUseObjectId(bulkOperation.getFilter()));
          Bson document = toBson(encodeKeyWhenUseObjectId(bulkOperation.getDocument()));
          com.mongodb.client.model.UpdateOptions updateOptions = new com.mongodb.client.model.UpdateOptions()
            .upsert(bulkOperation.isUpsert());
          if (bulkOperation.getCollation() != null) {
            updateOptions.collation(bulkOperation.getCollation().toMongoDriverObject());
          }
          if (bulkOperation.getHint() != null) {
            updateOptions.hint(toBson(bulkOperation.getHint()));
          }
          if (bulkOperation.getHintString() != null && !bulkOperation.getHintString().isEmpty()) {
            updateOptions.hintString(bulkOperation.getHintString());
          }
          if (bulkOperation.isMulti()) {
            result.add(new UpdateManyModel<>(filter, document, updateOptions));
          } else {
            result.add(new UpdateOneModel<>(filter, document, updateOptions));
          }
          break;
        default:
          throw new IllegalArgumentException("Unknown bulk operation type: " + bulkOperation.getClass());
      }
    }
    return result;
  }

  @Override
  public Future<Void> createCollection(String collectionName) {
    requireNonNull(collectionName, "collectionName cannot be null");

    Publisher<Void> publisher = (clientSession != null)
      ? holder.get().db.createCollection(clientSession, collectionName)
      : holder.get().db.createCollection(collectionName);

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<Void> createCollectionWithOptions(String collectionName, CreateCollectionOptions collectionOptions) {
    requireNonNull(collectionName, "collectionName cannot be null");

    Publisher<Void> publisher = (clientSession != null)
      ? holder.get().db.createCollection(clientSession, collectionName, collectionOptions.toMongoDriverObject())
      : holder.get().db.createCollection(collectionName, collectionOptions.toMongoDriverObject());

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<List<String>> getCollections() {
    Publisher<String> publisher = (clientSession != null)
      ? holder.get().db.listCollectionNames(clientSession)
      : holder.get().db.listCollectionNames();

    Promise<List<String>> promise = vertx.promise();
    publisher.subscribe(new BufferingSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<Void> dropCollection(String collection) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection);
    Publisher<Void> publisher = (clientSession != null)
      ? coll.drop(clientSession)
      : coll.drop();

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<Void> renameCollection(String oldCollectionName, String newCollectionName) {
    return renameCollectionWithOptions(oldCollectionName, newCollectionName, new RenameCollectionOptions());
  }

  @Override
  public Future<Void> renameCollectionWithOptions(String oldCollectionName, String newCollectionName, RenameCollectionOptions options) {
    requireNonNull(oldCollectionName, "oldCollectionName can not be null");
    requireNonNull(newCollectionName, "newCollectionName can not be null");
    requireNonNull(options, OPTIONS_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(oldCollectionName);
    MongoNamespace newNamespace = new MongoNamespace(coll.getNamespace().getDatabaseName(), newCollectionName);
    Publisher<Void> publisher = (clientSession != null)
      ? coll.renameCollection(clientSession, newNamespace, options.toMongoDriverObject())
      : coll.renameCollection(newNamespace, options.toMongoDriverObject());

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<Void> createIndex(String collection, JsonObject key) {
    return createIndexWithOptions(collection, key, new IndexOptions());
  }

  @Override
  public Future<Void> createIndexWithOptions(String collection, JsonObject key, IndexOptions options) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(key, FIELD_NAME_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection);
    com.mongodb.client.model.IndexOptions driverOpts = mongoIndexOptions(options);
    Publisher<String> publisher = (clientSession != null)
      ? coll.createIndex(clientSession, wrap(key), driverOpts)
      : coll.createIndex(wrap(key), driverOpts);

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<Void> createIndexes(String collection, List<IndexModel> indexes) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);

    final List<com.mongodb.client.model.IndexModel> transformIndexes = indexes.stream().map(it -> {
      if (it.getOptions() != null)
        return new com.mongodb.client.model.IndexModel(wrap(it.getKey()), mongoIndexOptions(it.getOptions()));
      else return new com.mongodb.client.model.IndexModel(wrap(it.getKey()));
    }).collect(Collectors.toList());

    Publisher<String> publisher = (clientSession != null)
      ? getCollection(collection).createIndexes(clientSession, transformIndexes)
      : getCollection(collection).createIndexes(transformIndexes);

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  private static Bson toBson(@Nullable JsonObject json) {
    return json == null ? null : BsonDocument.parse(json.encode());
  }

  @Override
  public Future<JsonArray> listIndexes(String collection) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection);
    ListIndexesPublisher<JsonObject> publisher = (clientSession != null)
      ? coll.listIndexes(clientSession, JsonObject.class)
      : coll.listIndexes(JsonObject.class);

    Promise<List<JsonObject>> promise = vertx.promise();
    publisher.subscribe(new BufferingSubscriber<>(promise));
    return promise.future().map(JsonArray::new);
  }

  @Override
  public Future<Void> dropIndex(String collection, String indexName) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(indexName, "indexName cannot be null");

    MongoCollection<JsonObject> coll = getCollection(collection);
    Publisher<Void> publisher = (clientSession != null)
      ? coll.dropIndex(clientSession, indexName)
      : coll.dropIndex(indexName);

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<Void> dropIndex(String collection, JsonObject key) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(key, FIELD_NAME_CANNOT_BE_NULL);

    MongoCollection<JsonObject> coll = getCollection(collection);
    Publisher<Void> publisher = (clientSession != null)
      ? coll.dropIndex(clientSession, wrap(key))
      : coll.dropIndex(wrap(key));

    Promise<Void> promise = vertx.promise();
    publisher.subscribe(new CompletionSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<@Nullable JsonObject> runCommand(String commandName, JsonObject command) {
    requireNonNull(commandName, "commandName cannot be null");
    requireNonNull(command, "command cannot be null");

    // The command name must be the first entry in the bson, so to ensure this we must recreate and add the command
    // name as first (JsonObject is internally ordered)
    JsonObject json = new JsonObject();
    Object commandVal = command.getValue(commandName);
    if (commandVal == null) {
      throw new IllegalArgumentException("commandBody does not contain key for " + commandName);
    }
    json.put(commandName, commandVal);
    command.forEach(entry -> {
      if (!entry.getKey().equals(commandName)) {
        json.put(entry.getKey(), entry.getValue());
      }
    });

    Publisher<JsonObject> publisher = (clientSession != null)
      ? holder.get().db.runCommand(clientSession, wrap(json), JsonObject.class)
      : holder.get().db.runCommand(wrap(json), JsonObject.class);

    Promise<JsonObject> promise = vertx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<@Nullable JsonObject> ping() {
    Promise<JsonObject> promise = vertx.promise();
    JsonObject pingCommand = new JsonObject().put("ping", 1);
    holder.get().db.runCommand(wrap(pingCommand), JsonObject.class).subscribe(new SingleResultSubscriber<>(promise));
    return promise.future();
  }

  @Override
  public Future<JsonArray> distinct(String collection, String fieldName, String resultClassname) {
    return distinct(collection, fieldName, resultClassname, (DistinctOptions) null);
  }

  @Override
  public Future<JsonArray> distinct(String collection, String fieldName, String resultClassname, DistinctOptions distinctOptions) {
    return distinctWithQuery(collection, fieldName, resultClassname, new JsonObject(), distinctOptions);
  }

  @Override
  public Future<JsonArray> distinctWithQuery(String collection, String fieldName, String resultClassname, JsonObject query) {
    return distinctWithQuery(collection, fieldName, resultClassname, query, (DistinctOptions) null);
  }

  @Override
  public Future<JsonArray> distinctWithQuery(String collection, String fieldName, String resultClassname, JsonObject query, DistinctOptions distinctOptions) {
    try {
      PromiseInternal<List<Object>> promise = vertx.promise();
      findDistinctValuesWithQuery(collection, fieldName, resultClassname, query, distinctOptions).subscribe(new BufferingSubscriber<>(promise));
      return promise.future().map(JsonArray::new);
    } catch (ClassNotFoundException e) {
      return vertx.getOrCreateContext().failedFuture(e);
    }
  }

  @Override
  public ReadStream<JsonObject> distinctBatch(String collection, String fieldName, String resultClassname) {
    return distinctBatch(collection, fieldName, resultClassname, null);
  }

  @Override
  public ReadStream<JsonObject> distinctBatch(String collection, String fieldName, String resultClassname, DistinctOptions distinctOptions) {
    return distinctBatchWithQuery(collection, fieldName, resultClassname, new JsonObject(), distinctOptions);
  }

  @Override
  public ReadStream<JsonObject> distinctBatchWithQuery(String collection, String fieldName, String resultClassname, JsonObject query) {
    return distinctBatchWithQuery(collection, fieldName, resultClassname, query, null);
  }

  @Override
  public ReadStream<JsonObject> distinctBatchWithQuery(String collection, String fieldName, String resultClassname, JsonObject query, DistinctOptions distinctOptions) {
    return distinctBatchWithQuery(collection, fieldName, resultClassname, query, FindOptions.DEFAULT_BATCH_SIZE, null);
  }

  @Override
  public ReadStream<JsonObject> distinctBatchWithQuery(String collection, String fieldName, String resultClassname, JsonObject query, int batchSize) {
    return distinctBatchWithQuery(collection, fieldName, resultClassname, query, batchSize, null);
  }

  @Override
  public ReadStream<JsonObject> distinctBatchWithQuery(String collection, String fieldName, String resultClassname, JsonObject query, int batchSize, DistinctOptions distinctOptions) {
    try {
      DistinctPublisher<?> distinctValuesWithQuery = findDistinctValuesWithQuery(collection, fieldName, resultClassname, query, distinctOptions);
      PublisherAdapter<?> readStream = new PublisherAdapter<>(vertx.getOrCreateContext(), distinctValuesWithQuery, batchSize);
      return new MappingStream<>(readStream, value -> new JsonObject().put(fieldName, value));
    } catch (ClassNotFoundException e) {
      return new FailedStream(e);
    }
  }

  @Override
  public Future<MongoGridFsClient> createDefaultGridFsBucketService() {
    return createGridFsBucketService("fs");
  }

  @Override
  public Future<MongoGridFsClient> createGridFsBucketService(String bucketName) {
    if (clientSession != null) {
      return Future.failedFuture(new IllegalStateException("GridFS is not supported on a session-scoped client"));
    }
    MongoGridFsClientImpl impl = new MongoGridFsClientImpl(vertx, this, getGridFSBucket(bucketName), holder.get().db.getCodecRegistry());
    return Future.succeededFuture(impl);
  }

  @Override
  public Future<MongoSession> startSession() {
    return startSessionInternal(null);
  }

  @Override
  public Future<MongoSession> startSession(ClientSessionOptions options) {
    requireNonNull(options, OPTIONS_CANNOT_BE_NULL);

    return startSessionInternal(options);
  }

  private Future<MongoSession> startSessionInternal(ClientSessionOptions options) {
    if (clientSession != null) {
      return Future.failedFuture(new IllegalStateException("Cannot start a nested session from a session-scoped client"));
    }

    final ClusterType clusterType = mongo.getClusterDescription().getType();
    if (clusterType == ClusterType.STANDALONE) {
      return Future.failedFuture(new IllegalStateException("Cluster type " + clusterType.name() +
        " does not support distributed transactions."));
    }

    final Publisher<ClientSession> publisher;
    try {
      publisher = clientSessionPublisher(options);
    } catch (Exception e) {
      return Future.failedFuture(e);
    }

    // the session is bound to the calling context, so that it is closed together with it
    final ContextInternal ctx = vertx.getOrCreateContext();
    final Promise<ClientSession> promise = ctx.promise();
    publisher.subscribe(new SingleResultSubscriber<>(promise));
    return promise.future().compose(session -> {
      MongoClient sessionClient = new MongoClientImpl(vertx, holder, useObjectId, session);
      MongoSessionImpl mongoSession = new MongoSessionImpl(ctx, sessionClient, session, options);
      sessions.add(mongoSession);
      mongoSession.closed().onComplete(ar -> sessions.remove(mongoSession));
      if (closed) {
        // the client was closed while the session was being started
        return mongoSession.close().transform(ar -> Future.failedFuture(new IllegalStateException("Client is closed")));
      }
      return Future.succeededFuture(mongoSession);
    });
  }

  private Publisher<ClientSession> clientSessionPublisher(ClientSessionOptions options) {
    return (options != null)
      ? mongo.startSession(options.toMongoDriverObject())
      : mongo.startSession();
  }

  @Override
  public <T> Future<@Nullable T> withTransaction(Function<MongoClient, Future<@Nullable T>> operations) {
    requireNonNull(operations, "operations cannot be null");
    return startSession().compose(session -> session.withTransaction(operations).eventually(session::close));
  }

  @Override
  public <T> Future<@Nullable T> withTransaction(Function<MongoClient, Future<@Nullable T>> operations, ClientSessionOptions options) {
    requireNonNull(operations, "operations cannot be null");
    return startSession(options).compose(session -> session.withTransaction(operations).eventually(session::close));
  }

  private GridFSBucket getGridFSBucket(String bucketName) {
    return GridFSBuckets.create(holder.get().db, bucketName);
  }

  @Override
  public ReadStream<JsonObject> aggregate(final String collection, final JsonArray pipeline) {
    return aggregateWithOptions(collection, pipeline, DEFAULT_AGGREGATE_OPTIONS);
  }

  @Override
  public ReadStream<JsonObject> aggregateWithOptions(final String collection, final JsonArray pipeline, final AggregateOptions options) {
    AggregatePublisher<JsonObject> view = doAggregate(collection, pipeline, options);
    return new PublisherAdapter<>(vertx.getOrCreateContext(), view, options.getBatchSize());
  }

  @Override
  public ReadStream<ChangeStreamDocument<JsonObject>> watch(final String collection, final JsonArray pipeline, boolean withUpdatedDoc, int batchSize) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(pipeline, PIPELINE_CANNOT_BE_NULL);
    MongoCollection<JsonObject> coll = getCollection(collection);
    final List<Bson> bpipeline = new ArrayList<>(pipeline.size());
    for (int i = 0; i < pipeline.size(); i++) {
      bpipeline.add(wrap(pipeline.getJsonObject(i)));
    }
    ChangeStreamPublisher<JsonObject> changeStreamPublisher = (clientSession != null)
      ? coll.watch(clientSession, bpipeline, JsonObject.class)
      : coll.watch(bpipeline, JsonObject.class);
    if (withUpdatedDoc) {
      // By default, only "insert" and "replace" operations return fullDocument
      // Following setting is for "update" operation to return fullDocument
      changeStreamPublisher.fullDocument(FullDocument.UPDATE_LOOKUP);
    }
    if (batchSize < 1) {
      batchSize = 1;
    }
    return new PublisherAdapter<>(vertx.getOrCreateContext(), changeStreamPublisher, batchSize);
  }

  private DistinctPublisher<?> findDistinctValuesWithQuery(String collection, String fieldName, String resultClassname, JsonObject query, DistinctOptions distinctOptions) throws ClassNotFoundException {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(fieldName, FIELD_NAME_CANNOT_BE_NULL);
    requireNonNull(query, QUERY_CANNOT_BE_NULL);

    JsonObject encodedQuery = deepEncodeKeyWhenUseObjectId(query);

    Bson bquery = wrap(encodedQuery);

    MongoCollection<JsonObject> mongoCollection = getCollection(collection);
    Class<?> resultClass = this.getClass().getClassLoader().loadClass(resultClassname);
    DistinctPublisher<?> distinctPublisher = (clientSession != null)
      ? mongoCollection.distinct(clientSession, fieldName, bquery, resultClass)
      : mongoCollection.distinct(fieldName, bquery, resultClass);
    return setDistinctOptions(distinctPublisher, distinctOptions);
  }

  private AggregatePublisher<JsonObject> doAggregate(final String collection, final JsonArray pipeline, final AggregateOptions aggregateOptions) {
    requireNonNull(collection, COLLECTION_CANNOT_BE_NULL);
    requireNonNull(pipeline, PIPELINE_CANNOT_BE_NULL);
    requireNonNull(aggregateOptions, "aggregateOptions cannot be null");
    final MongoCollection<JsonObject> coll = getCollection(collection);
    final List<Bson> bpipeline = new ArrayList<>(pipeline.size());
    for (int i = 0; i < pipeline.size(); i++) {
      bpipeline.add(wrap(pipeline.getJsonObject(i)));
    }
    AggregatePublisher<JsonObject> aggregate = (clientSession != null)
      ? coll.aggregate(clientSession, bpipeline, JsonObject.class)
      : coll.aggregate(bpipeline, JsonObject.class);

    if(aggregateOptions.getCollation() != null) {
      aggregate.collation(aggregateOptions.getCollation().toMongoDriverObject());
    }
    if (aggregateOptions.getBatchSize() != -1) {
      aggregate.batchSize(aggregateOptions.getBatchSize());
    }
    if (aggregateOptions.getMaxTime() > 0) {
      aggregate.maxTime(aggregateOptions.getMaxTime(), TimeUnit.MILLISECONDS);
    }
    if (aggregateOptions.getAllowDiskUse() != null) {
      aggregate.allowDiskUse(aggregateOptions.getAllowDiskUse());
    }
    return aggregate;
  }


  JsonArray deepEncodeKeyWhenUseObjectId(JsonArray arr) {
    if(!useObjectId) return arr;

    JsonArray newArr = new JsonArray(new ArrayList<>(arr.size()));

    for (Object item : arr) {
      if (item instanceof JsonArray) {
        newArr.add(deepEncodeKeyWhenUseObjectId((JsonArray) item));
      } else if(item instanceof List) {
        newArr.add(deepEncodeKeyWhenUseObjectId(new JsonArray((List) item)));
      } else if (item instanceof JsonObject) {
        newArr.add(deepEncodeKeyWhenUseObjectId((JsonObject) item));
      } else if (item instanceof Map) {
        newArr.add(deepEncodeKeyWhenUseObjectId(new JsonObject((Map) item)));
      } else {
        newArr.add(item);
      }
    }

    return newArr;
  }

  JsonObject deepEncodeKeyWhenUseObjectId(JsonObject json) {
    if(!useObjectId) return json;

    JsonObject newJson = new JsonObject(new LinkedHashMap<>(json.size()));

    for (Map.Entry<String, Object> entry : json) {
      String key = entry.getKey();
      Object value = entry.getValue();
      if (key.equals(ID_FIELD)
        && value instanceof String
        && ObjectId.isValid((String) value)) {
        newJson.put(key, new JsonObject().put(JsonObjectCodec.OID_FIELD, value));
      } else if (value instanceof JsonObject) {
        newJson.put(key, deepEncodeKeyWhenUseObjectId((JsonObject) value));
      } else if (value instanceof Map) {
        newJson.put(key, deepEncodeKeyWhenUseObjectId(new JsonObject((Map) value)));
      } else if (value instanceof JsonArray) {
        newJson.put(key, deepEncodeKeyWhenUseObjectId((JsonArray) value));
      } else if (value instanceof List) {
        newJson.put(key, deepEncodeKeyWhenUseObjectId(new JsonArray((List) value)));
      } else {
        newJson.put(key, value);
      }
    }

    return newJson;
  }

  JsonObject encodeKeyWhenUseObjectId(JsonObject json) {
    if (!useObjectId)
      return json;

    Object idString = json.getValue(ID_FIELD, null);
    if (idString instanceof String && ObjectId.isValid((String) idString)) {
      json.put(ID_FIELD, new JsonObject().put(JsonObjectCodec.OID_FIELD, idString));
    }

    return json;
  }

  private JsonObject decodeKeyWhenUseObjectId(JsonObject json) {
    if (!useObjectId) return json;

    Object idField = json.getValue(ID_FIELD, null);
    if (!(idField instanceof JsonObject)) return json;

    Object idString = ((JsonObject) idField).getValue(JsonObjectCodec.OID_FIELD, null);
    if (!(idString instanceof String)) return json;

    json.put(ID_FIELD, idString);

    return json;
  }

  private FindPublisher<JsonObject> doFind(String collection, JsonObject query, FindOptions options) {
    MongoCollection<JsonObject> coll = getCollection(collection);
    Bson bquery = wrap(deepEncodeKeyWhenUseObjectId(query));
    FindPublisher<JsonObject> find = (clientSession != null)
      ? coll.find(clientSession, bquery, JsonObject.class)
      : coll.find(bquery, JsonObject.class);
    if (options.getLimit() != -1) {
      find.limit(options.getLimit());
    }
    if (options.getSkip() > 0) {
      find.skip(options.getSkip());
    }
    if (options.getSort() != null) {
      find.sort(wrap(options.getSort()));
    }
    if (options.getFields() != null) {
      find.projection(wrap(options.getFields()));
    }
    if (options.getHint() != null) {
      find.hint(wrap(options.getHint()));
    }
    if (options.getHintString() != null && !options.getHintString().isEmpty()) {
      find.hintString(options.getHintString());
    }
    if(options.getCollation() != null) {
      find.collation(options.getCollation().toMongoDriverObject());
    }
    return find;
  }

  private MongoCollection<JsonObject> getCollection(String name) {
    return getCollection(name, null);
  }

  private MongoCollection<JsonObject> getCollection(String name, @Nullable WriteOption writeOption) {
    MongoCollection<JsonObject> coll = holder.get().db.getCollection(name, JsonObject.class);
    if (coll != null && writeOption != null) {
      coll = coll.withWriteConcern(WriteConcern.valueOf(writeOption.name()));
    }
    return coll;
  }

  private com.mongodb.client.model.IndexOptions mongoIndexOptions(IndexOptions options) {
    CollationOptions co = options.getCollation();
    com.mongodb.client.model.IndexOptions o = new com.mongodb.client.model.IndexOptions()
      .background(options.isBackground())
      .unique(options.isUnique())
      .name(options.getName())
      .sparse(options.isSparse())
      .expireAfter(options.getExpireAfter(TimeUnit.SECONDS), TimeUnit.SECONDS)
      .version(options.getVersion())
      .weights(toBson(options.getWeights()))
      .defaultLanguage(options.getDefaultLanguage())
      .languageOverride(options.getLanguageOverride())
      .textVersion(options.getTextVersion())
      .sphereVersion(options.getSphereVersion())
      .bits(options.getBits())
      .min(options.getMin())
      .max(options.getMax())
      .storageEngine(toBson(options.getStorageEngine()))
      .partialFilterExpression(toBson(options.getPartialFilterExpression()));
    if (co != null) {
      o.collation(co.toMongoDriverObject());
    }
    return o;
  }

  @Nullable JsonObjectBsonAdapter wrap(@Nullable JsonObject jsonObject) {
    return jsonObject == null ? null : new JsonObjectBsonAdapter(jsonObject);
  }

  private class MongoHolder implements io.vertx.core.internal.Closeable {
    com.mongodb.reactivestreams.client.MongoClient mongo;
    MongoDatabase db;
    JsonObject config;

    MongoHolder(JsonObject config) {
      this.config = config;
    }

    synchronized com.mongodb.reactivestreams.client.MongoClient mongo(Vertx vertx) {
      if (mongo == null) {
        MongoClientOptionsParser parser = new MongoClientOptionsParser(vertx, config);
        mongo = MongoClients.create(parser.settings());
        db = mongo.getDatabase(parser.database());
      }
      return mongo;
    }

    synchronized com.mongodb.reactivestreams.client.MongoClient mongo(Vertx vertx, MongoClientSettings settings) {
      if (mongo == null) {
        MongoClientOptionsParser parser = new MongoClientOptionsParser(vertx, config);
        mongo = MongoClients.create(settings);
        db = mongo.getDatabase(parser.database());
      }
      return mongo;
    }

    @Override
    public Future<Void> shutdown(Duration timeout) {
      java.io.Closeable client;
      synchronized (this) {
        client = mongo;
        mongo = null;
      }
      if (client != null) {
        return MongoClientImpl.this.vertx.executeBlocking(() -> {
          client.close();
          return null;
        });
      } else {
        return Future.succeededFuture();
      }
    }
  }
}
