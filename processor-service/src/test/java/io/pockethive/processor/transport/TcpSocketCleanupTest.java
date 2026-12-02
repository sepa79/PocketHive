package io.pockethive.processor.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.List;
import javax.net.SocketFactory;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;

class TcpSocketCleanupTest {
  private static final String HOST = "127.0.0.1";
  private static final int PORT = 12345;
  private static final int TIMEOUT = 1000;

  private final SocketFactory factory = mock(SocketFactory.class);
  private final TcpConnectionPool pool = new TcpConnectionPool(false, factory);

  @Test
  void closesSocketWhenTcpConnectFails() throws Exception {
    Socket socket = mock(Socket.class);
    IOException failure = new IOException("connect failed");
    when(factory.createSocket()).thenReturn(socket);
    doThrow(failure).when(socket).connect(any(SocketAddress.class), eq(TIMEOUT));

    assertThat(catchThrowable(this::acquire)).isSameAs(failure);
    verify(socket).close();
  }

  @Test
  void closesSocketWhenTlsHandshakeFailsAndKeepsTheOriginalFailure() throws Exception {
    SSLSocket socket = mock(SSLSocket.class);
    SSLHandshakeException failure = new SSLHandshakeException("peer closed");
    IOException closeFailure = new IOException("close failed");
    doThrow(failure).when(socket).startHandshake();
    doThrow(closeFailure).when(socket).close();

    Throwable actual = catchThrowable(() -> TcpSocketConnector.connect(socket, HOST, PORT, TIMEOUT));

    assertThat(actual).isSameAs(failure);
    assertThat(actual.getSuppressed()).containsExactly(closeFailure);
    verify(socket).close();
  }

  @Test
  void closesNewSocketWhenConfigurationFails() throws Exception {
    Socket socket = mock(Socket.class);
    SocketException failure = new SocketException("setting timeout failed");
    when(factory.createSocket()).thenReturn(socket);
    doThrow(failure).when(socket).setSoTimeout(TIMEOUT);

    assertThat(catchThrowable(this::acquire)).isSameAs(failure);
    verify(socket).close();
  }

  @Test
  void closesReusedSocketWhenConfigurationFails() throws Exception {
    Socket socket = mock(Socket.class);
    SocketException failure = new SocketException("setting timeout failed");
    when(socket.isConnected()).thenReturn(true);
    when(factory.createSocket()).thenReturn(socket);
    pool.release(acquire());
    doThrow(failure).when(socket).setSoTimeout(TIMEOUT);

    assertThat(catchThrowable(this::acquire)).isSameAs(failure);
    verify(socket).close();
    verify(factory).createSocket();
  }

  @Test
  void closesReturningSocketFromAnEvictedPoolEvenAfterReplacement() throws Exception {
    Socket inFlight = mock(Socket.class);
    Socket failed = mock(Socket.class);
    Socket idle = mock(Socket.class);
    Socket replacement = mock(Socket.class);
    when(replacement.isConnected()).thenReturn(true);
    when(factory.createSocket()).thenReturn(inFlight, failed, idle, replacement);
    TcpPooledSocket outstanding = acquire();
    TcpPooledSocket broken = acquire();
    pool.release(acquire());

    pool.discard(broken, new IOException("exchange failed"));
    pool.release(acquire());
    pool.release(outstanding);

    verify(inFlight).close();
    verify(failed).close();
    verify(idle).close();
    assertThat(acquire().socket()).isSameAs(replacement);
    verify(replacement, never()).close();
  }

  @Test
  void lateFailureFromAnEvictedPoolLeavesTheReplacementPoolUsable() throws Exception {
    Socket lateFailure = mock(Socket.class);
    Socket firstFailure = mock(Socket.class);
    Socket replacement = mock(Socket.class);
    when(replacement.isConnected()).thenReturn(true);
    when(factory.createSocket()).thenReturn(lateFailure, firstFailure, replacement);
    TcpPooledSocket outstanding = acquire();
    pool.discard(acquire(), new IOException("first failure"));
    pool.release(acquire());

    pool.discard(outstanding, new IOException("late failure"));

    verify(lateFailure).close();
    assertThat(acquire().socket()).isSameAs(replacement);
    verify(replacement, never()).close();
  }

  @Test
  void closesSocketReturnedAfterShutdown() throws Exception {
    Socket socket = mock(Socket.class);
    when(factory.createSocket()).thenReturn(socket);
    TcpPooledSocket outstanding = acquire();

    pool.closeAll();
    pool.release(outstanding);

    verify(socket).close();
  }

  @Test
  void closesOverflowSocketAndDrainsTheRestOnShutdown() throws Exception {
    List<Socket> sockets = List.of(mock(Socket.class), mock(Socket.class), mock(Socket.class),
        mock(Socket.class), mock(Socket.class));
    when(factory.createSocket()).thenReturn(sockets.get(0), sockets.subList(1, sockets.size()).toArray(Socket[]::new));
    List<TcpPooledSocket> borrowed = List.of(acquire(), acquire(), acquire(), acquire(), acquire());

    borrowed.forEach(pool::release);

    verify(sockets.getLast()).close();
    pool.closeAll();
    for (Socket socket : sockets) {
      verify(socket).close();
    }
  }

  private TcpPooledSocket acquire() throws Exception {
    return pool.acquire(HOST, PORT, false, TIMEOUT, true, true);
  }
}
