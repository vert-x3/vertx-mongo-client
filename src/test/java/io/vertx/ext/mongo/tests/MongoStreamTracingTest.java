package io.vertx.ext.mongo.tests;

import io.vertx.core.Context;
import io.vertx.core.VertxBuilder;
import io.vertx.core.VertxOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.spi.tracing.SpanKind;
import io.vertx.core.spi.tracing.TagExtractor;
import io.vertx.core.spi.tracing.VertxTracer;
import io.vertx.core.streams.ReadStream;
import io.vertx.core.tracing.TracingPolicy;
import io.vertx.ext.mongo.MongoClient;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BiConsumer;

public class MongoStreamTracingTest extends MongoTestBase {

  private final List<TracingPolicy> policies = new ArrayList<>();

  @Override
  protected VertxBuilder createVertxBuilder(VertxOptions options) {
    return super.createVertxBuilder(options).withTracer(ignored -> new VertxTracer<Void, Void>() {
      @Override
      public <R> Void sendRequest(Context context, SpanKind kind, TracingPolicy policy, R request, String operation,
                                  BiConsumer<String, String> headers, TagExtractor<R> tags) {
        policies.add(policy);
        return null;
      }
    });
  }

  @Test
  public void shouldHonorStreamTracingPolicy() {
    for (TracingPolicy policy : Arrays.asList(TracingPolicy.ALWAYS, TracingPolicy.IGNORE)) {
      MongoClient client = MongoClient.create(vertx, getConfig().put("tracingPolicy", policy.name()));
      String collection = randomCollection();
      try {
        policies.clear();
        for (ReadStream<?> stream : Arrays.asList(
          client.findBatch(collection, new JsonObject()),
          client.distinctBatch(collection, "field", String.class.getName()),
          client.aggregate(collection, new JsonArray()),
          client.watch(collection, new JsonArray(), false, 1))) {
          stream.handler(item -> {});
          stream.handler(null);
        }
        assertEquals(policy == TracingPolicy.IGNORE ? Collections.emptyList() : Collections.nCopies(4, policy), policies);
      } finally {
        client.close().await();
      }
    }
  }
}
