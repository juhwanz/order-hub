package eai.local;

import eai.config.AppConfig;
import org.mockftpserver.core.command.Command;
import org.mockftpserver.core.command.CommandHandler;
import org.mockftpserver.core.command.CommandNames;
import org.mockftpserver.core.command.ReplyCodes;
import org.mockftpserver.core.session.DefaultSession;
import org.mockftpserver.core.session.Session;
import org.mockftpserver.fake.FakeFtpServer;
import org.mockftpserver.fake.UserAccount;
import org.mockftpserver.fake.command.AbstractFakeCommandHandler;
import org.mockftpserver.fake.command.StorCommandHandler;
import org.mockftpserver.fake.filesystem.DirectoryEntry;
import org.mockftpserver.fake.filesystem.FileEntry;
import org.mockftpserver.fake.filesystem.FileSystemEntry;
import org.mockftpserver.fake.filesystem.UnixFakeFileSystem;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

/** 회계 FTP를 대신하는 서버. 올린 파일은 메모리에만 있고 끝나면 사라진다. */
public final class LocalFtpServer implements AutoCloseable {

    private static final List<String> UNSUPPORTED_FILE_COMMANDS = List.of(
            CommandNames.RETR, CommandNames.DELE, CommandNames.RNFR, CommandNames.RNTO,
            CommandNames.APPE, CommandNames.STOU, CommandNames.MKD, CommandNames.RMD);

    private final LoopbackFtpServer server;
    private final String directory;

    private LocalFtpServer(LoopbackFtpServer server, String directory) {
        this.server = server;
        this.directory = directory;
    }

    /** 포트에 0을 넣으면 비어 있는 포트를 쓴다. */
    public static LocalFtpServer start(AppConfig.Ftp settings) throws IOException {
        UploadFileSystem files = new UploadFileSystem();
        files.add(new DirectoryEntry(settings.directory()));

        // MockFtpServer는 포트가 겹쳐도 예외를 던지지 않는다. 포트를 먼저 열어 실패를 바로 알린다.
        ServerSocket socket = openLoopbackSocket(settings.port());
        LoopbackFtpServer server = new LoopbackFtpServer(socket);
        server.setServerControlPort(settings.port());
        server.setFileSystem(files);
        server.addUserAccount(new UserAccount(settings.user(), settings.password(), "/"));
        server.setCommandHandler(CommandNames.LIST, new ByteLengthListHandler());
        server.setCommandHandler(CommandNames.STOR, new CreateFileHandler(files));
        CommandHandler unsupported = server.getCommandHandler(CommandNames.UNSUPPORTED);
        for (String command : UNSUPPORTED_FILE_COMMANDS) {
            server.setCommandHandler(command, unsupported);
        }
        server.start();
        return new LocalFtpServer(server, settings.directory());
    }

    public int port() {
        return server.getServerControlPort();
    }

    /** 올라온 파일의 이름과 내용. */
    public Map<String, byte[]> files() throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        for (Object entry : server.getFileSystem().listFiles(directory)) {
            FileEntry file = (FileEntry) entry;
            files.put(file.getName(), file.createInputStream().readAllBytes());
        }
        return files;
    }

    /** 명령 하나의 처리를 바꾼다. 테스트에서 진짜 처리 앞뒤에 오류를 끼워 넣는다. */
    public void intercept(String command, UnaryOperator<CommandHandler> change) {
        server.setCommandHandler(command, change.apply(server.getCommandHandler(command)));
    }

    /** index번째(0부터) 연결을 클라이언트가 닫았는지. 그 연결의 명령을 처리하는 중에만 쓴다. */
    public boolean isClosedByClient(int index) throws IOException {
        Socket socket = server.connections.get(index);
        socket.setSoTimeout(500);
        try {
            return socket.getInputStream().read() == -1;
        } catch (SocketTimeoutException stillOpen) {
            return false;
        }
    }

    @Override
    public void close() {
        server.stop();
    }

    private static ServerSocket openLoopbackSocket(int port) throws IOException {
        return new ServerSocket(port, 50, InetAddress.getLoopbackAddress());
    }

    private static final class LoopbackFtpServer extends FakeFtpServer {
        private final List<Socket> connections = new CopyOnWriteArrayList<>();
        private Map<String, CommandHandler> handlers;

        LoopbackFtpServer(ServerSocket socket) {
            this.serverSocketFactory = port -> socket;
        }

        @Override
        public void setCommandHandler(String name, CommandHandler handler) {
            super.setCommandHandler(name, handler);
            // 상위 클래스 생성자가 기본 핸들러를 등록할 때도 이 메서드를 호출한다.
            if (handlers == null) {
                handlers = new HashMap<>();
            }
            handlers.put(Command.normalizeName(name), handler);
        }

        @Override
        protected Session createSession(Socket socket) {
            connections.add(socket);
            return new LoopbackSession(socket, handlers);
        }
    }

    private static final class LoopbackSession extends DefaultSession {
        private ServerSocket passiveSocket;

        LoopbackSession(Socket socket, Map<String, CommandHandler> handlers) {
            super(socket, handlers);
            // 수동 모드 데이터 소켓은 제어 소켓과 별도로 열린다.
            this.serverSocketFactory = this::openPassiveSocket;
        }

        private ServerSocket openPassiveSocket(int port) throws IOException {
            closePassiveSocket();
            passiveSocket = openLoopbackSocket(port);
            return passiveSocket;
        }

        @Override
        public void run() {
            try {
                super.run();
            } finally {
                closePassiveSocket();
            }
        }

        private void closePassiveSocket() {
            // 전송 전에 명령이 거부되면 라이브러리가 수동 모드 소켓을 닫을 기회가 없다.
            if (passiveSocket != null) {
                try {
                    passiveSocket.close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }

    private static final class UploadFileSystem extends UnixFakeFileSystem {
        String uploadKey(String path) {
            return normalize(path);
        }
    }

    private static final class CreateFileHandler extends StorCommandHandler {
        private final UploadFileSystem files;
        private final Set<String> uploads = ConcurrentHashMap.newKeySet();

        CreateFileHandler(UploadFileSystem files) {
            this.files = files;
        }

        @Override
        protected void handle(Command command, Session session) {
            verifyLoggedIn(session);
            String path = files.uploadKey(getRealPath(session, getOutputFile(command)));
            // 서로 다른 연결이 같은 경로에 동시에 새 파일을 만들지 못하게 한다.
            if (!uploads.add(path)) {
                sendReply(session, ReplyCodes.WRITE_FILE_ERROR);
                return;
            }
            try {
                if (files.exists(path)) {
                    sendReply(session, ReplyCodes.WRITE_FILE_ERROR);
                    return;
                }
                super.handle(command, session);
            } finally {
                uploads.remove(path);
            }
        }
    }

    /** 기본 구현은 바이트 수 대신 글자 수만큼만 보내, 한글 파일명이 있으면 목록 끝이 잘린다. */
    private static final class ByteLengthListHandler extends AbstractFakeCommandHandler {
        @Override
        protected void handle(Command command, Session session) {
            verifyLoggedIn(session);
            StringBuilder lines = new StringBuilder();
            for (Object entry : getFileSystem().listFiles(getRealPath(session, command.getParameter(0)))) {
                lines.append(getFileSystem().formatDirectoryListing((FileSystemEntry) entry)).append("\r\n");
            }
            byte[] listing = lines.toString().getBytes(StandardCharsets.UTF_8);

            sendReply(session, ReplyCodes.TRANSFER_DATA_INITIAL_OK);
            session.openDataConnection();
            session.sendData(listing, listing.length);
            session.closeDataConnection();
            sendReply(session, ReplyCodes.TRANSFER_DATA_FINAL_OK);
        }
    }
}
