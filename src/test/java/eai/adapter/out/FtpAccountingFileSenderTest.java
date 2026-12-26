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

import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 진짜 FTP 연결로 docs/interfaces.md의 IF-02 결과 판단 표를 확인한다. 오류는 서버의 명령 처리에 끼워 넣는다. */
class FtpAccountingFileSenderTest {

    private static final String FILE = "주문목록_홍길동_20260101_090000000.csv";
    private static final byte[] CONTENT = "A001,똠방각하\r\n".getBytes(StandardCharsets.UTF_8);
    private static final int TRANSFER_DONE = 226;
    /** 소켓 버퍼에 다 들어가지 않아, 서버가 받지 않으면 보내다 멈추는 크기. */
    private static final byte[] LARGE = new byte[20 * 1024 * 1024];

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

    /** 알려 줘야만 UTF-8로 읽는 서버가 있다. 이 명령을 모르는 서버에도 올라가는 것은 다른 테스트가 모두 확인한다. */
    @Test
    void 파일을_올리거나_다시_연결해_확인하기_전에_파일명이_UTF8이라고_알린다() throws Exception {
        List<String> commands = new CopyOnWriteArrayList<>();
        server.intercept("OPTS", unknown -> (command, session) -> {
            commands.add("OPTS " + String.join(" ", command.getParameters()));
            session.sendReply(200, "ok");
        });
        server.intercept("STOR", real -> (command, session) -> {
            commands.add("STOR");
            closeInsteadOfFinalReply(real).handleCommand(command, session);
        });
        server.intercept("LIST", real -> (command, session) -> {
            commands.add("LIST");
            real.handleCommand(command, session);
        });

        sender().send(FILE, CONTENT);

        assertEquals(List.of("OPTS UTF8 ON", "STOR", "OPTS UTF8 ON", "LIST"), commands);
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
        // 목록에는 1바이트짜리 파일이 있다.
        server.intercept("STOR", real -> receiveWithoutSaving(TRANSFER_DONE));

        assertFailure(Kind.NOT_COMPLETED, sender());
    }

    @Test
    void 다_받은_뒤에_저장하지_못했다고_답하면_다시_올려도_된다() throws Exception {
        server.intercept("STOR", real -> receiveWithoutSaving(451));

        assertFailure(Kind.NOT_COMPLETED, sender());
    }

    /** 소켓 쓰기에는 시간 제한이 없다. 끊지 않으면 이후 회계 요청이 다시 켤 때까지 모두 거절된다. */
    @Test
    void 서버가_데이터를_받다_멈추면_시간_제한_뒤에_끊고_목록을_확인한다() throws Exception {
        CountDownLatch checked = new CountDownLatch(1);
        AtomicInteger lists = new AtomicInteger();
        server.intercept("STOR", real -> (command, session) -> {
            session.sendReply(150, "ok");
            session.openDataConnection();
            checked.await(30, TimeUnit.SECONDS);
        });
        server.intercept("LIST", real -> (command, session) -> {
            lists.incrementAndGet();
            real.handleCommand(command, session);
        });

        try {
            FileSendException error = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(FileSendException.class, () -> sender().send(FILE, LARGE)));
            // 끝까지 보내지 못했으므로 온전한 파일이 될 수 없다.
            assertEquals(Kind.NOT_COMPLETED, error.kind(), error.getMessage());
        } finally {
            checked.countDown();
        }

        assertEquals(1, lists.get());
    }

    /** 감시 스레드가 업로드가 막 끝난 순간에 깨어나면, 이어서 연 목록 조회 연결을 끊을 수 있다. */
    @Test
    void 끊을_대상으로_업로드_연결만_기억하고_목록_조회_연결은_기억하지_않는다() throws Exception {
        FtpAccountingFileSender.UploadClient client = new FtpAccountingFileSender.UploadClient();
        try {
            client.connect("127.0.0.1", server.port());
            client.enterLocalPassiveMode();
            assertTrue(client.login("tester", "test-password") && client.changeWorkingDirectory("/upload"));
            client.listFiles();
            assertNull(client.uploadSocket());

            assertTrue(client.storeFile("a.csv", new ByteArrayInputStream(CONTENT)));
            Socket upload = client.uploadSocket();
            assertNotNull(upload);

            assertEquals(1, client.listFiles().length);
            assertSame(upload, client.uploadSocket());
        } finally {
            client.disconnect();
        }
    }

    @Test
    void 느려도_계속_받는_서버라면_시간_제한을_넘겨도_끊지_않는다() throws Exception {
        AtomicInteger received = new AtomicInteger();
        server.intercept("STOR", real -> (command, session) -> {
            session.sendReply(150, "ok");
            session.openDataConnection();
            while (received.get() < LARGE.length) {
                received.addAndGet(session.readData(Math.min(LARGE.length / 10, LARGE.length - received.get())).length);
                Thread.sleep(400);
            }
            session.closeDataConnection();
            session.sendReply(TRANSFER_DONE, "done");
        });

        // 이 서버는 파일을 만들지 않는다. 다 받았다는 답까지 읽었으면 끊지 않은 것이다.
        FileSendException error = assertThrows(FileSendException.class, () -> sender().send(FILE, LARGE));

        assertEquals(Kind.UNKNOWN, error.kind(), error.getMessage());
        assertEquals(LARGE.length, received.get());
    }

    /** 목록의 이름이 다르게 보이거나, 받는 쪽이 바로 가져갔을 수 있다. */
    @Test
    void 성공_응답을_받았는데_목록에_없으면_알_수_없음이다() throws Exception {
        server.intercept("STOR", real -> receiveWithoutSaving(TRANSFER_DONE));

        assertFailure(Kind.UNKNOWN, sender());
    }

    /** 서버가 아직 쓰는 중일 수 있다. 다시 올리면 온전한 파일이 두 개가 된다. */
    @Test
    void 다_보냈는데_응답이_없고_목록의_크기가_작으면_알_수_없음이다() throws Exception {
        sender().send(FILE, new byte[] {1});
        server.intercept("STOR", real -> {
            CommandHandler receive = receiveWithoutSaving(TRANSFER_DONE);
            return closeInsteadOfFinalReply(receive);
        });

        assertFailure(Kind.UNKNOWN, sender());
    }

    /** 한 계정에 연결을 하나만 허용하는 서버에서는 앞 연결이 열려 있으면 확인할 수 없다. */
    @Test
    void 새로_연결해_확인하기_전에_앞_연결을_닫는다() throws Exception {
        CountDownLatch checked = new CountDownLatch(1);
        server.intercept("STOR", real -> (command, session) ->
                real.handleCommand(command, onFinalReply(session, () -> checked.await(30, TimeUnit.SECONDS))));
        AtomicInteger logins = new AtomicInteger();
        AtomicBoolean firstClosed = new AtomicBoolean();
        server.intercept("USER", real -> (command, session) -> {
            if (logins.incrementAndGet() == 2) {
                firstClosed.set(server.isClosedByClient(0));
            }
            real.handleCommand(command, session);
        });

        try {
            sender().send(FILE, CONTENT);
        } finally {
            checked.countDown();
        }

        assertTrue(firstClosed.get());
    }

    /** 목록 형식은 SYST의 답으로 정한다. 올린 뒤에야 모르는 형식인 것을 알면 지울 수 없는 파일만 쌓인다. */
    @Test
    void 목록_형식을_알_수_없는_서버에는_올리지_않는다() throws Exception {
        server.intercept("SYST", real -> (command, session) -> session.sendReply(502, "refused"));
        assertFailure(Kind.NOT_COMPLETED, sender());

        server.intercept("SYST", real -> (command, session) -> session.sendReply(215, "SOMETHING ELSE"));
        assertFailure(Kind.NOT_COMPLETED, sender());

        assertEquals(Set.of(), server.files().keySet());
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

    /** 데이터를 끝까지 받지만 파일은 만들지 않는다. */
    private static CommandHandler receiveWithoutSaving(int reply) {
        return (command, session) -> {
            session.sendReply(150, "ok");
            session.openDataConnection();
            session.readData();
            session.closeDataConnection();
            session.sendReply(reply, "done");
        };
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
