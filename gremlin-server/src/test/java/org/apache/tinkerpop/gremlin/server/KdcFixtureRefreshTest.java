package org.apache.tinkerpop.gremlin.server;

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.security.URIParameter;
import javax.security.auth.Subject;
import javax.security.auth.login.Configuration;
import javax.security.auth.login.LoginContext;
import org.ietf.jgss.GSSContext;
import org.ietf.jgss.GSSManager;
import org.ietf.jgss.GSSName;
import org.ietf.jgss.Oid;
import org.junit.Test;

public class KdcFixtureRefreshTest {

  private static final String KRB5_CONFIG = "java.security.krb5.conf";

  @Test
  public void shouldObtainServiceTicketAfterKdcChangesPort() throws Exception {
    final String previousConfig = System.getProperty(KRB5_CONFIG);
    final String baseDir = System.getProperty("basedir");
    final var jaasFile = Path.of(baseDir, "src/test/resources/org/apache/tinkerpop/gremlin/server",
        "gremlin-console-jaas.conf");
    final Configuration config =
        Configuration.getInstance("JavaLoginConfig", new URIParameter(jaasFile.toUri()));

    try {
      final var first = new KdcFixture(baseDir);
      final int firstPort;
      try {
        first.setUp();
        firstPort = first.getPort();
        // Prime the Java Kerberos configuration and contact the first server.
        requestServiceTicket(config, "GremlinConsole2", first.serverPrincipal);
      } finally {
        first.close();
      }

      final var second = new KdcFixture(baseDir);
      try {
        try (var blocker = new ServerSocket()) {
          try {
            blocker.bind(new InetSocketAddress(firstPort));
          } catch (BindException occupied) {
            // Kerby's wildcard port probe also cannot select this port.
          }
          second.setUp();
        }
        assertNotEquals(firstPort, second.getPort());
        // A cache login alone does not contact the server. This request must reach the second one.
        requestServiceTicket(config, "GremlinConsole", second.serverPrincipal);
      } finally {
        second.close();
      }
    } finally {
      if (previousConfig == null) {
        System.clearProperty(KRB5_CONFIG);
      } else {
        System.setProperty(KRB5_CONFIG, previousConfig);
      }
    }
  }

  private static void requestServiceTicket(final Configuration config, final String loginEntry,
      final String principal) throws Exception {
    final var subject = new Subject();
    final var login = new LoginContext(loginEntry, subject, null, config);
    login.login();
    try {
      Subject.callAs(subject, () -> {
        final var manager = GSSManager.getInstance();
        final var kerberos = new Oid("1.2.840.113554.1.2.2");
        final var service = manager.createName(principal, GSSName.NT_USER_NAME, kerberos);
        final var context = manager.createContext(service, kerberos, null, GSSContext.DEFAULT_LIFETIME);
        try {
          final byte[] token = context.initSecContext(new byte[0], 0, 0);
          assertTrue("Expected an initial token containing a service ticket",
              token != null && token.length > 0);
        } finally {
          context.dispose();
        }
        return null;
      });
    } finally {
      login.logout();
    }
  }
}
