package com.jetbrains.youtrackdb.api;

import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.GlobalMetricsListeners;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphFactory;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import javax.annotation.Nonnull;
import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.commons.configuration2.Configuration;

public final class YourTracks {

  private YourTracks() {
  }

  /// Register a process-wide listener for embedded Gremlin query completion.
  /// A traversal reports only if its strategies installed the metrics step.
  /// An outer begin captures registry membership. Later changes do not affect that transaction.
  /// A query without an active transaction at first advance reads the live registry once.
  /// Process-wide listeners run in registration order before transaction listeners.
  /// The metrics strategy can open a transaction for inspection without claiming it for the caller.
  /// At first advance, the step fixes the selection, tracking identifiers and threshold override.
  /// Without an active transaction, both identifiers are absent.
  /// Listener exceptions, linkage errors and assertion errors do not stop later callbacks.
  /// The error log receives only the listener and failure class names as diagnostic data.
  /// A logging failure stops delivery only if it is a [VirtualMachineError] or [ThreadDeath].
  /// Register listeners only from trusted code. The same listener can serve concurrent sessions.
  /// This method has the same support level as the internal [QueryMetricsListener] type.
  ///
  /// @return true if this object was not already registered
  /// @throws NullPointerException if the listener is null
  public static boolean registerGlobalQueryListener(@Nonnull QueryMetricsListener listener) {
    return GlobalMetricsListeners.registerQueryListener(listener);
  }

  /// Remove this query listener object from future selections.
  /// Open transactions and operations that already selected it keep their selection.
  /// This method has the same support level as the internal [QueryMetricsListener] type.
  ///
  /// @return true if this object was registered
  /// @throws NullPointerException if the listener is null
  public static boolean removeGlobalQueryListener(@Nonnull QueryMetricsListener listener) {
    return GlobalMetricsListeners.removeQueryListener(listener);
  }

  /// Register an outer write-commit listener without database or user filters.
  /// Each outer begin captures process-wide listeners in registration order.
  /// Commit calls them before listeners attached to that transaction.
  /// See [TransactionMetricsListener] for the delivery and failure rules.
  /// Register listeners only from trusted code. The same listener can serve concurrent sessions.
  /// This method has the same support level as the internal [TransactionMetricsListener] type.
  ///
  /// @return true if this object was not already registered
  /// @throws NullPointerException if the listener is null
  public static boolean registerGlobalTransactionListener(
      @Nonnull TransactionMetricsListener listener) {
    return GlobalMetricsListeners.registerTransactionListener(listener);
  }

  /// Remove this write-commit listener object from future transaction selections.
  /// Open transactions keep their selection.
  /// This method has the same support level as the internal [TransactionMetricsListener] type.
  ///
  /// @return true if this object was registered
  /// @throws NullPointerException if the listener is null
  public static boolean removeGlobalTransactionListener(
      @Nonnull TransactionMetricsListener listener) {
    return GlobalMetricsListeners.removeTransactionListener(listener);
  }

  /// Create a new YouTrackDB manager instance for an embedded deployment with the default
  /// configuration.
  ///
  /// A created instance is cached and reused if the method is called for the second time unless
  /// it is closed by the user.
  ///
  /// @param directoryPath the directory where the databases are stored. For in memory database
  ///                      use "."
  public static YouTrackDB instance(@Nonnull String directoryPath) {
    return instance(directoryPath, new BaseConfiguration());
  }

  /// Create a new YouTrackDB manager instance for an embedded deployment with the default
  /// configuration.
  ///
  /// A created instance is cached and reused if the method is called for the second time unless
  /// it is closed by the user.
  ///
  /// @param directoryPath the directory where the databases are stored. For in memory database
  ///                      use "."
  public static YouTrackDB instance(@Nonnull Path directoryPath) {
    return instance(directoryPath.toAbsolutePath().normalize().toString(), new BaseConfiguration());
  }

  /// Create a new YouTrackDB manager instance for an embedded deployment with custom
  /// configuration.
  ///
  /// A created instance is cached and reused if the method is called for the second time unless
  /// it is closed by the user.
  ///
  /// @param directoryPath the directory where the databases are stored. For in memory database
  ///                      use "."
  /// @param configuration custom configuration for current environment
  public static YouTrackDB instance(@Nonnull String directoryPath,
      @Nonnull Configuration configuration) {
    return YTDBGraphFactory.ytdbInstance(directoryPath, configuration);
  }

  /// Create a new YouTrackDB manager instance for an embedded deployment with custom
  /// configuration.
  ///
  /// A created instance is cached and reused if the method is called for the second time unless it
  /// is closed by the user.
  ///
  /// @param directoryPath the directory where the databases are stored. For in memory database use
  ///                      "."
  /// @param configuration custom configuration for current environment
  public static YouTrackDB instance(@Nonnull Path directoryPath,
      @Nonnull Configuration configuration) {
    return YTDBGraphFactory.ytdbInstance(directoryPath.toAbsolutePath().normalize().toString(),
        configuration);
  }

  /// Creates a new YouTrackDB manager instance for a case when YTDB database is managed by Gremlin
  /// Server.
  ///
  /// @param serverAddress server address
  /// @param serverPort    server port
  /// @see YouTrackDB#createSystemUser(String, String, String...)
  /// @see YouTrackDB#createSystemUser(String, String, PredefinedSystemRole...)
  public static YouTrackDB instance(@Nonnull String serverAddress, int serverPort) {
    try {
      var cls = YourTracks.class.getClassLoader()
          .loadClass("com.jetbrains.youtrackdb.internal.driver.YouTrackDBRemote");
      var method = cls.getMethod("instance", String.class, int.class);
      return (YouTrackDB) method.invoke(null, serverAddress, serverPort);
    } catch (ClassNotFoundException e) {
      throw new RuntimeException("YTDB remote driver is not registered in class path.", e);
    } catch (NoSuchMethodException e) {
      throw new RuntimeException("Invalid YTDB remote driver method signature.", e);
    } catch (InvocationTargetException e) {
      throw new RuntimeException("Error during YTDB remote driver invocation.", e.getCause());
    } catch (IllegalAccessException e) {
      throw new RuntimeException(e);
    }
  }

  /// Creates a new YouTrackDB manager instance for a case when YTDB database is managed by Gremlin
  /// Server.
  ///
  /// The name of passed in user should belong to the user either registered in the server
  /// configuration or system database.
  ///
  /// Integration with SSO and user directories is going to be added soon.
  ///
  /// @param serverAddress server address
  /// @param serverPort    server port
  /// @param username      user name
  /// @param password      user password
  /// @see YouTrackDB#createSystemUser(String, String, String...)
  /// @see YouTrackDB#createSystemUser(String, String, PredefinedSystemRole...)
  public static YouTrackDB instance(@Nonnull String serverAddress, int serverPort,
      @Nonnull String username,
      @Nonnull String password) {
    try {
      var cls = YourTracks.class.getClassLoader()
          .loadClass("com.jetbrains.youtrackdb.internal.driver.YouTrackDBRemote");
      var method = cls.getMethod("instance", String.class, int.class, String.class, String.class);
      return (YouTrackDB) method.invoke(null, serverAddress, serverPort, username, password);
    } catch (ClassNotFoundException e) {
      throw new RuntimeException("YTDB remote driver is not registered in class path.", e);
    } catch (NoSuchMethodException e) {
      throw new RuntimeException("Invalid YTDB remote driver method signature.", e);
    } catch (InvocationTargetException e) {
      throw new RuntimeException("Error during YTDB remote driver invocation.", e);
    } catch (IllegalAccessException e) {
      throw new RuntimeException(e);
    }
  }

  /// Creates a new YouTrackDB manager instance for a case when YTDB database is managed by Gremlin
  /// Server. The name of passed in user should belong to the user either registered in the server
  /// configuration or system database.
  ///
  /// Server connection will use port `8182` by default.
  ///
  /// Integration with SSO and user directories is going to be added soon.
  ///
  /// As username and password are already passed during establishing the connection, the method
  /// [YouTrackDB#openTraversal(String)] is recommended to be used to send Gremlin queries to the
  /// server.
  ///
  /// @param serverAddress server address
  /// @param username      user name
  /// @param password      user password
  /// @see YouTrackDB#createSystemUser(String, String, String...)
  /// @see YouTrackDB#createSystemUser(String, String, PredefinedSystemRole...)
  public static YouTrackDB instance(@Nonnull String serverAddress, @Nonnull String username,
      @Nonnull String password) {
    try {
      var cls = YourTracks.class.getClassLoader()
          .loadClass("com.jetbrains.youtrackdb.internal.driver.YouTrackDBRemote");
      var method = cls.getMethod("instance", String.class, String.class, String.class);
      return (YouTrackDB) method.invoke(null, serverAddress, username, password);
    } catch (ClassNotFoundException e) {
      throw new RuntimeException("YTDB remote driver is not registered in class path.", e);
    } catch (NoSuchMethodException e) {
      throw new RuntimeException("Invalid YTDB remote driver method signature.", e);
    } catch (InvocationTargetException e) {
      throw new RuntimeException("Error during YTDB remote driver invocation.", e);
    } catch (IllegalAccessException e) {
      throw new RuntimeException(e);
    }
  }
}
