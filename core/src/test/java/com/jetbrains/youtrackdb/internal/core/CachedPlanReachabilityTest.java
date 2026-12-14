package com.jetbrains.youtrackdb.internal.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import java.util.Map;
import org.junit.Test;

public class CachedPlanReachabilityTest {

  @Test
  public void classIntrospectionDoesNotHidePlanOwnedReferences() {
    var publisher = mock(DatabaseSessionEmbedded.class);
    var type = Resident.class;
    type.getDeclaredFields();

    CachedPlanReachability.assertDetached(publisher,
        Map.of("fixture", Map.of("entry", new Resident(type, null))));
    assertThatThrownBy(() -> CachedPlanReachability.assertDetached(publisher,
        Map.of("fixture", Map.of("entry", new Resident(type, publisher)))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("fixture.values[0].Resident.session");
  }

  @Test
  public void directlyReferencedClassLoaderCannotHidePublisher() {
    var publisher = mock(DatabaseSessionEmbedded.class);
    var resident = new LoaderResident(new SessionLoader(publisher));
    var loaderPath = "fixture.values[0].LoaderResident.loader";

    // The walk must fail if it finds the publisher or cannot finish inspecting the loader.
    assertThatThrownBy(() -> CachedPlanReachability.assertDetached(publisher,
        Map.of("fixture", Map.of("entry", resident))))
        .isInstanceOf(AssertionError.class)
        .satisfies(failure -> assertThat(failure.getMessage()).satisfiesAnyOf(
            path -> assertThat(path).contains(loaderPath + ".SessionLoader.session"),
            path -> assertThat(path).startsWith("Cannot read " + loaderPath + "."),
            path -> assertThat(path).startsWith(
                "Reachability walk exceeded its size limit at " + loaderPath + ".")));
  }

  private record Resident(Class<?> type, DatabaseSessionEmbedded session) {
  }

  private record LoaderResident(ClassLoader loader) {
  }

  private static final class SessionLoader extends ClassLoader {

    private final DatabaseSessionEmbedded session;

    private SessionLoader(DatabaseSessionEmbedded session) {
      this.session = session;
    }
  }
}
