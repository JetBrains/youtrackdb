package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import javax.annotation.Nullable;

/** Invocation-local coordinates whose membership was proved in the admission schema view. */
public final class RuntimeRidListBinding {

  private final RecordId[] members;

  private RuntimeRidListBinding(RecordId[] members) {
    this.members = members;
  }

  static @Nullable RuntimeRidListBinding admit(Object[] ids, SchemaClassInternal startClass) {
    var members = new RecordId[ids.length];
    var seen = new HashSet<RecordId>(ids.length);
    for (int i = 0; i < ids.length; i++) {
      var rid = StartStepRecogniser.toRecordId(ids[i]);
      if (rid == null) {
        return null;
      }
      var coordinate = switch (rid) {
        case RecordId recordId -> recordId;
        case ChangeableRecordId changeable -> new RecordId(changeable.copy());
        default -> new RecordId(rid);
      };
      if (!coordinate.isPersistent()
          || !startClass.hasPolymorphicCollectionId(coordinate.getCollectionId())
          || !seen.add(coordinate)) {
        return null;
      }
      members[i] = coordinate;
    }
    return new RuntimeRidListBinding(members);
  }

  public int size() {
    return members.length;
  }

  public Iterator<? extends RID> iterator() {
    return Arrays.asList(members).iterator();
  }
}
