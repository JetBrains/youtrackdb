package com.jetbrains.youtrackdb.internal.core.gremlin;

import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import it.unimi.dsi.fastutil.HashCommon;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import javax.annotation.Nullable;

/**
 * The element owns this table. The table holds each holder through a node indexed by thread ID.
 * Each holder owns its entity and refers weakly to its owner thread.
 */
final class ElementEntityHolders {

  private static final int CLEANUP_LIMIT = 16;
  private static final int MAX_CAPACITY = 1 << 30;

  private final ReferenceQueue<Thread> collectedThreads = new ReferenceQueue<>();
  private volatile AtomicReferenceArray<Node> buckets = new AtomicReferenceArray<>(4);

  // Writers hold this table's monitor. Readers only follow bucket heads and forward links.
  private int size;

  @Nullable Holder find(Thread thread, long threadId) {
    var table = buckets;
    for (var node = table.get(bucket(threadId, table)); node != null; node = node.next) {
      var holder = node.holder;
      if (holder.threadId == threadId && holder.refersTo(thread)) {
        return holder;
      }
    }
    return null;
  }

  synchronized Holder add(Thread thread, long threadId, Entity entity) {
    var holder = new Holder(thread, threadId, entity, collectedThreads);
    var table = buckets;
    if (size >= table.length() && table.length() < MAX_CAPACITY) {
      // The average cost per add is constant. One add copies the table when it doubles.
      var larger = new AtomicReferenceArray<Node>(table.length() * 2);
      for (int i = 0; i < table.length(); i++) {
        var tail = table.get(i);
        if (tail != null) {
          while (tail.next != null) {
            tail = tail.next;
          }
          // Preserve newest-first order, including multiple holders created by a reentrant load.
          for (var node = tail; node != null; node = node.previous) {
            prepend(larger, new Node(node.holder), bucket(node.holder.threadId, larger));
          }
        }
      }
      // Update backlinks only after the new table is complete. Old readers use forward links.
      for (int i = 0; i < larger.length(); i++) {
        for (var node = larger.get(i); node != null; node = node.next) {
          node.holder.node = node;
        }
      }
      buckets = larger;
      table = larger;
    }

    // A reused ID can leave an older holder in this bucket until its reference is queued.
    var node = new Node(holder);
    prepend(table, node, bucket(threadId, table));
    holder.node = node;
    size++;
    return holder;
  }

  void cleanCollectedHolders() {
    for (int cleaned = 0; cleaned < CLEANUP_LIMIT; cleaned++) {
      var holder = (Holder) collectedThreads.poll();
      if (holder == null) {
        return;
      }
      remove(holder);
    }
  }

  private synchronized void remove(Holder holder) {
    // The holder points to its exact node in the current table, even after a resize.
    var node = holder.node;
    var next = node.next;
    var previous = node.previous;
    if (next != null) {
      next.previous = previous;
    }
    if (previous == null) {
      var table = buckets;
      table.set(bucket(holder.threadId, table), next);
    } else {
      previous.next = next;
    }

    // Leave the unlinked node's forward link intact for readers already in this chain.
    holder.node = null;
    size--;
  }

  private static void prepend(AtomicReferenceArray<Node> table, Node node, int index) {
    var head = table.get(index);
    node.next = head;
    if (head != null) {
      head.previous = node;
    }
    table.set(index, node);
  }

  private static int bucket(long threadId, AtomicReferenceArray<Node> table) {
    return (int) HashCommon.murmurHash3(threadId) & (table.length() - 1);
  }

  static final class Holder extends WeakReference<Thread> {

    private final long threadId;
    // The bucket head publishes the initial entity. Only the verified owner can use it.
    Entity entity;

    // Writer-only backlink for constant-time removal, including when thread IDs collide.
    private Node node;

    private Holder(Thread thread, long threadId, Entity entity, ReferenceQueue<Thread> queue) {
      super(thread, queue);
      this.threadId = threadId;
      this.entity = entity;
    }
  }

  private static final class Node {

    private final Holder holder;
    @Nullable private volatile Node next;
    @Nullable private Node previous;

    private Node(Holder holder) {
      this.holder = holder;
    }
  }
}
