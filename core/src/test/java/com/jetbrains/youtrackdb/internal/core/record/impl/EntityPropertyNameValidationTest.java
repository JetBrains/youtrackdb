package com.jetbrains.youtrackdb.internal.core.record.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.Test;

public class EntityPropertyNameValidationTest extends DbTestBase {

  private static final String FORBIDDEN = ":,;= ";

  @Test
  public void fastCheckAndRecordValidatorsAgreeWithTheNameRulesAcrossUtf16() throws Exception {
    var predicate = EntityImpl.class.getDeclaredMethod("isCommonPropertyName", String.class);
    predicate.setAccessible(true);
    session.executeInTx(tx -> {
      var vertex = tx.newVertex();
      var entities = new EntityImpl[] {
          (EntityImpl) tx.newEntity(), (EntityImpl) vertex,
          (EntityImpl) tx.newEdge(vertex, vertex)
      };

      // Cover the graph parity names, including the record overrides and their error order.
      for (var name : Arrays.asList(null, "", "@rid", "@bad:key", " \t", "x:y", "a,b", "a;b",
          "a b", "a=b", "7:x", "7x", " x", "plain", "_x9", "name-", "éclair", "name ", "In",
          "Out", "~meta", "in_Friend", "out_Friend", "in_Friend:", "out_Friend:", "in", "out",
          "~bad:name", "λ", "a中", "name.last", "name", "storedNull", "denied", "absent", "link",
          "links", "missingLink", "missing")) {
        check(name, predicate, entities);
      }

      for (int code = Character.MIN_VALUE; code <= Character.MAX_VALUE; code++) {
        var c = (char) code;
        check(String.valueOf(c), predicate, entities);
        check(c + "a", predicate, entities);
        check("a" + c, predicate, entities);
        check("a" + c + "b", predicate, entities);
      }
    });
  }

  private static void check(String name, Method predicate, EntityImpl[] entities) {
    var withoutMetadata = baseFailure(name, false);
    var withMetadata = baseFailure(name, true);
    var expectedFast = withoutMetadata == null && startsWithLetterOrUnderscore(name)
        && !containsForbiddenCharacter(name);
    try {
      var actualFast = (boolean) predicate.invoke(null, name);
      if (expectedFast != actualFast) {
        assertEquals("Fast check must accept exactly valid names with a letter or underscore"
            + " first and no forbidden characters: " + describe(name), expectedFast, actualFast);
      }
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }

    for (var entity : entities) {
      // getProperty uses true. setPropertyAndReturnType uses false through FULL validation.
      checkValidator(entity, name, false, withoutMetadata);
      checkValidator(entity, name, true, withMetadata);
    }
  }

  private static Failure baseFailure(String name, boolean allowMetadata) {
    if (name == null) {
      return illegalName("Name is null");
    }
    var trimmed = name.trim();
    if (trimmed.isEmpty()) {
      return illegalName("Name is empty");
    }
    char first = name.charAt(0);
    if (allowMetadata && (first == '@' || first == '~')) {
      return null;
    }
    if (containsForbiddenCharacter(trimmed)) {
      return illegalName("Invalid property name '" + name);
    }
    if (!startsWithLetterOrUnderscore(name)) {
      return new Failure(DatabaseException.class,
          "Property name has to start with a letter or underscore, provided " + name);
    }
    return null;
  }

  private static boolean startsWithLetterOrUnderscore(String name) {
    return name.charAt(0) == '_' || Character.isLetter(name.charAt(0));
  }

  private static boolean containsForbiddenCharacter(String name) {
    for (int i = 0; i < FORBIDDEN.length(); i++) {
      if (name.indexOf(FORBIDDEN.charAt(i)) >= 0) {
        return true;
      }
    }
    return false;
  }

  private static void checkValidator(EntityImpl entity, String name, boolean allowMetadata,
      Failure expected) {
    if (entity instanceof EdgeEntityImpl) {
      // The edge checks its endpoint keys before the base rule, even for null.
      if (name == null) {
        expected = new Failure(NullPointerException.class,
            "Cannot invoke \"String.equals(Object)\" because \"name\" is null");
      } else if (name.equals("in") || name.equals("out")) {
        expected = booked(name);
      }
    } else if (entity instanceof VertexEntityImpl && expected == null
        && (name.startsWith("in_") || name.startsWith("out_"))) {
      expected = booked(name);
    }

    try {
      entity.validatePropertyName(name, allowMetadata);
    } catch (RuntimeException exception) {
      var actual = new Failure(exception.getClass(), exception.getMessage());
      if (!actual.equals(expected)) {
        assertEquals(validatorContext(entity, name, allowMetadata), expected, actual);
      }
      return;
    }
    if (expected != null) {
      fail(validatorContext(entity, name, allowMetadata) + " accepted but expected " + expected);
    }
  }

  private static String validatorContext(EntityImpl entity, String name, boolean allowMetadata) {
    return entity.getClass().getSimpleName() + " must match the existing rule for "
        + describe(name) + " with allowMetadata=" + allowMetadata;
  }

  private static String describe(String name) {
    return name == null ? "null"
        : Arrays.toString(name.chars().mapToObj("%04x"::formatted).toArray());
  }

  private static Failure booked(String name) {
    return illegalName(
        "Property name " + name + " is booked as a name that can be used to manage edges.");
  }

  private static Failure illegalName(String message) {
    return new Failure(IllegalArgumentException.class, message);
  }

  private record Failure(Class<? extends RuntimeException> type, String message) {
  }
}
