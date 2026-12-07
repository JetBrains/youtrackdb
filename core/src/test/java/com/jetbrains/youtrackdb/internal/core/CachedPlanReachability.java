package com.jetbrains.youtrackdb.internal.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.cache.Cache;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.index.IndexAbstract;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/** Checks the plan-owned portion of resident cache values without running garbage collection. */
public final class CachedPlanReachability {

  private static final int MAX_OBJECTS = 20_000;

  private CachedPlanReachability() {
  }

  public static Map<?, ?> residents(Object owner, Class<?> declaringClass, String field)
      throws NoSuchFieldException {
    var cache = (Cache<?, ?>) read(owner, declaringClass.getDeclaredField(field), field);
    return Map.copyOf(cache.asMap());
  }

  public static void assertDetached(
      DatabaseSessionEmbedded publisher, Map<String, ? extends Map<?, ?>> caches) {
    var retainedPaths = new ArrayList<String>();
    for (var cache : caches.entrySet()) {
      assertThat(cache.getValue()).as("%s resident values", cache.getKey()).isNotEmpty();
      var pending = new ArrayDeque<Edge>();
      var ordinal = 0;
      for (var value : cache.getValue().values()) {
        pending.addLast(new Edge(value, cache.getKey() + ".values[" + ordinal++ + "]"));
      }
      var visited = Collections.newSetFromMap(new IdentityHashMap<>());
      while (!pending.isEmpty()) {
        var edge = pending.removeFirst();
        var value = edge.value();
        if (!visited.add(value)) {
          continue;
        }
        if (visited.size() > MAX_OBJECTS) {
          throw new AssertionError("Reachability walk exceeded its size limit at " + edge.path());
        }
        if (value == publisher) {
          retainedPaths.add(edge.path());
          continue;
        }
        // IndexManager owns these indexes for the database. Their storage is shared by sessions.
        if (value instanceof IndexAbstract) {
          continue;
        }
        // Class tokens hold JVM metadata shared outside the plan.
        if (value instanceof Class<?>) {
          continue;
        }
        var type = value.getClass();
        if (type.isArray()) {
          if (!type.getComponentType().isPrimitive()) {
            for (int i = 0; i < Array.getLength(value); i++) {
              enqueue(pending, Array.get(value, i), edge.path() + "[" + i + "]");
            }
          }
          continue;
        }
        for (var current = type; current != null; current = current.getSuperclass()) {
          for (var field : current.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
              var path = edge.path() + "." + current.getSimpleName() + "." + field.getName();
              enqueue(pending, read(value, field, path), path);
            }
          }
        }
      }
    }
    assertThat(retainedPaths).as("Paths to the exact closed publishing session").isEmpty();
  }

  private static void enqueue(ArrayDeque<Edge> pending, Object value, String path) {
    if (value != null) {
      pending.addLast(new Edge(value, path));
    }
  }

  private static Object read(Object owner, Field field, String path) {
    try {
      field.setAccessible(true);
      return field.get(owner);
    } catch (IllegalAccessException | RuntimeException e) {
      throw new AssertionError("Cannot read " + path, e);
    }
  }

  private record Edge(Object value, String path) {
  }
}
