package com.jetbrains.youtrackdb.internal.core.gremlin;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionPool;
import com.jetbrains.youtrackdb.internal.core.db.SessionPoolImpl;
import org.apache.commons.configuration2.Configuration;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.util.GraphFactoryClass;

@Graph.OptIn(Graph.OptIn.SUITE_STRUCTURE_STANDARD)
@Graph.OptIn(Graph.OptIn.SUITE_PROCESS_STANDARD)
@GraphFactoryClass(YTDBGraphFactory.class)
public class YTDBGraphEmbedded extends YTDBGraphImplAbstract {
  static {
    registerOptimizationStrategies(YTDBGraphEmbedded.class);
  }

  private final SessionPool sessionPool;

  public YTDBGraphEmbedded(SessionPool sessionPool,
      Configuration configuration) {
    super(configuration);
    this.sessionPool = sessionPool;
  }

  @Override
  public void close() {
    super.close();
    sessionPool.close();
  }

  @Override
  public boolean isOpen() {
    return !sessionPool.isClosed();
  }

  public void checkVertexResetSettings() {
    if (!(sessionPool instanceof SessionPoolImpl pool)) {
      throw new IllegalStateException(
          "Cannot reset traversal: live translation settings are unavailable. Use a fresh traversal.");
    }
    if (!pool.permitsVertexReset(this::borrowedStorageForReset)) {
      throw new IllegalStateException(
          "Cannot reset traversal while both translation switches are on. Use a fresh traversal.");
    }
  }

  @Override
  public DatabaseSessionEmbedded acquireSession() {
    return sessionPool.acquire();
  }
}
