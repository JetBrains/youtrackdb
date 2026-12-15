package com.jetbrains.youtrackdb.internal.core.storage.ridbag;

import static org.junit.Assert.assertEquals;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.LinkBagValue;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BTreeBasedLinkBagPositionTest {

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  @Test
  public void scanIncludesAStoredPositionAboveTheIntRangeInTheLastCollection() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(folder.newFolder().toPath())) {
      manager.create("links", DatabaseType.MEMORY, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
      try (var session =
          (DatabaseSessionEmbedded) manager.open("links", "admin", DbTestBase.ADMIN_PASSWORD)) {
        int owner = session.getMetadata().getSchema().createClass("Owner", 1).getCollectionIds()[0];
        var rid = new RecordId(RID.COLLECTION_MAX, 5_000_000_000L);
        var trees = session.getBTreeCollectionManager();
        var operations = session.getStorage().getAtomicOperationsManager();
        var pointer = operations.calculateInsideAtomicOperation(op -> {
          var created = trees.createBTree(owner, op, session);
          trees.loadIsolatedBTree(created).put(op, rid,
              new LinkBagValue(1, rid.getCollectionId(), rid.getCollectionPosition(), false));
          return created;
        });
        var bag = new BTreeBasedLinkBag(session, pointer, 0, Integer.MAX_VALUE);
        var scanned = new ArrayList<RID>();
        operations.executeInsideAtomicOperation(op -> bag.btreeSpliterator(op)
            .forEachRemaining(entry -> scanned.add(entry.primaryRid())));
        assertEquals(List.of(rid), scanned);
      }
    }
  }
}
