package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.FileSendException;
import eai.flow.FileSendException.Kind;
import eai.local.LocalFtpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockftpserver.core.command.CommandHandler;
import org.mockftpserver.core.session.Session;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** 진짜 FTP 연결로 docs/interfaces.md의 IF-02 결과 판단 표를 확인한다. 오류는 서버의 명령 처리에 끼워 넣는다. */
class FtpAccountingFileSenderTest {

    private static final String FILE = "주문목록_홍길동_20260101_090000000.csv";
    private static final byte[] CONTENT = "A001,똠방각하\r\n".getBytes(StandardCharsets.UTF_8);
    private static final int TRANSFER_DONE = 226;

    private LocalFtpServer server;

    @BeforeEach
    void open() throws Exception {
        server = LocalFtpServer.start(settings(0, "test-password", "/upload"));
    }

    @AfterEach
    void close() {
        server.close();
    }

    @Test
    void 한글_이름의_파일을_받은_바이트_그대로_올린다() throws Exception {
        sender().send(FILE, CONTENT);

        assertEquals(Set.of(FILE), server.files().keySet());
        assertArrayEquals(CONTENT, server.files().get(FILE));
    }

    // 전송을 시작하기 전의 실패

    @Test
    void 접속이나_로그인이나_폴더_이동에_실패하면_다시_올려도_된다() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertFailure(Kind.NOT_COMPLETED, sender(settings(closedPort, "test-password", "/upload")));
        assertFailure(Kind.NOT_COMPLETED, sender(settings(server.port(), "wrong-password", "/upload")));
        assertFailure(Kind.NOT_COMPLETED, sender(settings(server.port(), "test-password", "/none")));
        assertEquals(Set.of(), server.files().keySet());
    }

    @Test
    void 연결만_받고_답하지_않는_서버는_시간_제한_뒤에_포기한다() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertFailure(
                    Kind.NOT_COMPLETED, sender(settings(silent.getLocalPort(), "test-password", "/upload"))));
        }
    }

    // 전송을 시작한 뒤의 실패

    @Test
    void 올라갔지만_응답을_못_받으면_목록을_확인하고_성공으로_본다() throws Exception {
        server.intercept("STOR", real -> closeInsteadOfFinalReply(real));

        sender().send(FILE, CONTENT);

        assertArrayEquals(CONTENT, server.files().get(FILE));
        assertEquals(1, server.files().size());
    }

    @Test
    void 올라갔지만_응답이_시간_제한을_넘겨도_새로_연결해_확인한다() throws Exception {
        CountDownLatch checked = new CountDownLatch(1);
        server.intercept("STOR", real -> (command, session) ->
                real.handleCommand(command, onFinalReply(session, () -> checked.await(30, TimeUnit.SECONDS))));

        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> sender().send(FILE, CONTENT));
        } finally {
            checked.countDown();
        }

        assertEquals(1, server.files().size());
    }

    @Test
    void 서버가_파일을_거부하면_다시_올려도_된다() throws Exception {
        server.intercept("STOR", real -> (command, session) -> session.sendReply(550, "refused"));

        assertFailure(Kind.NOT_COMPLETED, sender());
        assertEquals(Set.of(), server.files().keySet());
    }

    @Test
    void 성공_응답을_받아도_크기가_다르면_실패다() throws Exception {
        sender().send(FILE, new byte[] {1});
        server.intercept("STOR", real -> (command, session) -> {
            // 데이터는 받지 않고 받았다고만 답한다. 목록에는 1바이트짜리 파일이 있다.
            session.sendReply(150, "ok");
            session.openDataConnection();
            session.closeDataConnection();
            session.sendReply(TRANSFER_DONE, "ok");
        });

        assertFailure(Kind.NOT_COMPLETED, sender());
    }

    // 목록을 확인할 수 없음

    /** FTPClient는 목록 조회를 거부당해도 예외 없이 빈 목록을 준다. 파일이 없다고 보면 또 올리게 된다. */
    @Test
    void 목록_조회를_거부당하면_알_수_없음이다() throws Exception {
        server.intercept("LIST", real -> (command, session) -> session.sendReply(550, "refused"));

        assertFailure(Kind.UNKNOWN, sender());
        assertEquals(1, server.files().size());
    }

    @Test
    void 응답도_못_받고_다시_연결할_수도_없으면_알_수_없음이다() throws Exception {
        server.intercept("STOR", real -> closeInsteadOfFinalReply(real));
        AtomicInteger logins = new AtomicInteger();
        server.intercept("USER", real -> (command, session) -> {
            if (logins.incrementAndGet() > 1) {
                session.sendReply(421, "busy");
                session.close();
            } else {
                real.handleCommand(command, session);
            }
        });

        assertFailure(Kind.UNKNOWN, sender());
        assertEquals(1, server.files().size());
    }

    @Test
    void 목록을_받다가_끊기면_새로_연결해_확인한다() throws Exception {
        AtomicInteger lists = new AtomicInteger();
        server.intercept("LIST", real -> (command, session) -> {
            if (lists.incrementAndGet() == 1) {
                session.close();
            } else {
                real.handleCommand(command, session);
            }
        });

        sender().send(FILE, CONTENT);

        assertEquals(2, lists.get());
    }

    /** FTPClient는 해석하지 못한 줄을 알리지 않고 뺀다. 그 줄이 방금 올린 파일일 수 있다. */
    @Test
    void 목록에_읽을_수_없는_줄이_있으면_파일이_없다고_단정하지_않는다() throws Exception {
        server.intercept("LIST", real -> (command, session) -> {
            byte[] listing = "?? unreadable ??\r\n".getBytes(StandardCharsets.UTF_8);
            session.sendReply(150, "ok");
            session.openDataConnection();
            session.sendData(listing, listing.length);
            session.closeDataConnection();
            session.sendReply(TRANSFER_DONE, "ok");
        });

        assertFailure(Kind.UNKNOWN, sender());
    }

    // 도우미

    private interface Action {
        void run() throws Exception;
    }

    private static CommandHandler closeInsteadOfFinalReply(CommandHandler real) {
        return (command, session) -> real.handleCommand(command, onFinalReply(session, () -> {
        }));
    }

    /** 파일은 진짜로 저장하고, 끝났다는 응답 대신 action을 한 뒤 연결을 끊는다. */
    private static Session onFinalReply(Session session, Action action) {
        return (Session) Proxy.newProxyInstance(FtpAccountingFileSenderTest.class.getClassLoader(),
                new Class<?>[]{Session.class}, (proxy, method, args) -> {
                    if (method.getName().equals("sendReply") && args[0].equals(TRANSFER_DONE)) {
                        action.run();
                        session.close();
                        return null;
                    }
                    try {
                        return method.invoke(session, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 이력에 남는 메시지다. 접속 정보가 들어가면 안 된다. */
    private static void assertFailure(Kind kind, FtpAccountingFileSender sender) {
        FileSendException error = assertThrows(FileSendException.class, () -> sender.send(FILE, CONTENT));
        assertEquals(kind, error.kind(), error.getMessage());
        assertNull(error.getCause());
        for (String secret : new String[] {"127.0.0.1", "tester", "password", "홍길동", "/none"}) {
            assertFalse(error.getMessage().contains(secret), error.getMessage());
        }
    }

    private FtpAccountingFileSender sender() {
        return sender(settings(server.port(), "test-password", "/upload"));
    }

    private static FtpAccountingFileSender sender(AppConfig.Ftp settings) {
        return new FtpAccountingFileSender(settings,
                new AppConfig.Timeouts(Duration.ofSeconds(1), Duration.ofSeconds(1)));
    }

    private static AppConfig.Ftp settings(int port, String password, String directory) {
        return new AppConfig.Ftp("127.0.0.1", port, "tester", password, directory, 3);
    }
}
