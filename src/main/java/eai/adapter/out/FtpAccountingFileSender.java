package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.AccountingFileSender;
import eai.flow.FileSendException;
import eai.flow.FileSendException.Kind;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPCmd;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.parser.DefaultFTPFileEntryParserFactory;
import org.apache.commons.net.ftp.parser.ParserInitializationException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/** 회계 FTP에 파일을 올린다. 응답이 아니라 목록에 있는 크기로 결과를 정한다. */
public final class FtpAccountingFileSender implements AccountingFileSender {

    private static final Logger LOG = Logger.getLogger(FtpAccountingFileSender.class.getName());

    /** 파일을 보낸 뒤 서버가 한 답. */
    private enum Reply {
        DONE, REFUSED, NONE
    }

    /**
     * 막힌 쓰기는 데이터 소켓을 닫아야만 풀린다. FTPClient는 그 소켓을 내주지 않아 열릴 때 기억해 둔다.
     * 목록 조회도 데이터 소켓을 새로 연다. 그것까지 기억하면 업로드가 막 끝난 순간에 목록 조회를 끊을 수 있다.
     */
    static final class UploadClient extends FTPClient {
        private volatile Socket uploadSocket;

        @Override
        protected Socket _openDataConnection_(String command, String argument) throws IOException {
            Socket socket = super._openDataConnection_(command, argument);
            if (command.equals(FTPCmd.STOR.getCommand())) {
                uploadSocket = socket;
            }
            return socket;
        }

        Socket uploadSocket() {
            return uploadSocket;
        }
    }

    private final AppConfig.Ftp ftp;
    private final AppConfig.Timeouts timeouts;

    public FtpAccountingFileSender(AppConfig.Ftp ftp, AppConfig.Timeouts timeouts) {
        this.ftp = ftp;
        this.timeouts = timeouts;
    }

    @Override
    public void send(String fileName, byte[] content) throws FileSendException {
        ByteArrayInputStream data = new ByteArrayInputStream(content);
        Reply reply = Reply.NONE;
        OptionalLong size;
        UploadClient client = new UploadClient();
        try {
            openDirectory(client);
            // 전송을 시작한 뒤에는 오류가 나도 올라갔을 수 있다. 반드시 목록으로 확인한다.
            try {
                reply = store(client, fileName, data) ? Reply.DONE : Reply.REFUSED;
                size = findSize(client, fileName);
            } catch (IOException e) {
                LOG.warning("회계 FTP 연결에 문제가 생겨 새로 연결해 확인합니다. " + describe(client, e));
                // 늦게 온 응답을 다음 명령의 답으로 읽을 수 있어 쓰던 연결은 버린다.
                // 계정마다 연결을 하나만 허용하는 서버도 있어 먼저 닫는다.
                disconnect(client);
                size = findSizeOverNewConnection(fileName);
            }
        } catch (IOException e) {
            throw new FileSendException(Kind.NOT_COMPLETED, "회계 FTP에 접속할 수 없습니다. " + describe(client, e));
        } finally {
            disconnect(client);
        }

        if (size.isPresent() && size.getAsLong() == content.length) {
            return;
        }
        boolean surelyNotCompleted = switch (reply) {
            // 다 썼다는 파일이 목록에 없으면 이름이 다르게 보이거나 받는 쪽이 이미 가져갔을 수 있다.
            case DONE -> size.isPresent();
            case REFUSED -> true;
            // 끝까지 보냈다면 서버가 아직 쓰는 중일 수 있다. 덜 보냈다면 온전한 파일이 될 수 없다.
            case NONE -> data.available() > 0;
        };
        throw new FileSendException(surelyNotCompleted ? Kind.NOT_COMPLETED : Kind.UNKNOWN, size.isPresent()
                ? "올린 파일의 크기가 다릅니다. 보낸 크기: " + content.length + ", 목록의 크기: " + size.getAsLong()
                : "올린 파일이 목록에 없습니다.");
    }

    /** 소켓 쓰기에는 시간 제한이 없어, 서버가 받지 않으면 끝나지 않는다. 다른 스레드가 지켜보다 멈추면 끊는다. */
    private boolean store(UploadClient client, String fileName, ByteArrayInputStream data) throws IOException {
        CountDownLatch finished = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> disconnectIfStalled(client, data, finished));
        try {
            return client.storeFile(fileName, data);
        } finally {
            finished.countDown();
        }
    }

    /** 응답 제한 시간마다 남은 양을 본다. 줄지 않았으면 멈춘 것이다. 느려도 줄고 있으면 끊지 않는다. */
    private void disconnectIfStalled(UploadClient client, ByteArrayInputStream data, CountDownLatch finished) {
        int before = -1;
        try {
            while (!finished.await(timeouts.response().toMillis(), TimeUnit.MILLISECONDS)) {
                Socket socket = client.uploadSocket();
                int left = data.available();
                if (socket != null && left == before) {
                    LOG.warning("회계 FTP가 데이터를 받지 않아 연결을 끊습니다.");
                    socket.close();
                    return;
                }
                before = socket == null ? -1 : left;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            LOG.warning("회계 FTP 데이터 연결을 닫지 못했습니다. " + describe(client, e));
        }
    }

    /** 여기서 실패하면 아직 아무것도 보내지 않았다. */
    private void openDirectory(FTPClient client) throws IOException {
        client.setControlEncoding("UTF-8");
        client.setConnectTimeout(millis(timeouts.connect()));
        client.setDefaultTimeout(millis(timeouts.response()));
        client.setDataTimeout(timeouts.response());
        client.connect(ftp.host(), ftp.port());
        // 접속하면 기본값으로 돌아가므로 접속한 뒤에 정한다.
        client.enterLocalPassiveMode();
        boolean loggedIn = FTPReply.isPositiveCompletion(client.getReplyCode())
                && client.login(ftp.user(), ftp.password());
        if (loggedIn) {
            // 알려 줘야만 파일명을 UTF-8로 읽는 서버가 있다. 깨진 이름으로 올라가면 고칠 수 없다.
            // 이 명령을 모르는 서버는 거부만 하므로 답을 확인하지 않는다.
            client.sendCommand("OPTS", "UTF8 ON");
        }
        boolean ready = loggedIn
                && client.setFileType(FTP.BINARY_FILE_TYPE)
                && client.changeWorkingDirectory(ftp.directory());
        if (!ready) {
            throw new IOException("FTP 서버가 거부했습니다.");
        }
        // 목록 형식을 모르면 올린 뒤에 확인할 수 없다. 지울 수 없는 파일을 올리기 전에 알아낸다.
        try {
            new DefaultFTPFileEntryParserFactory().createFileEntryParser(client.getSystemType());
        } catch (ParserInitializationException e) {
            throw new IOException("목록 형식을 알 수 없습니다.", e);
        }
    }

    private OptionalLong findSizeOverNewConnection(String fileName) throws FileSendException {
        FTPClient client = new FTPClient();
        try {
            openDirectory(client);
            return findSize(client, fileName);
        } catch (IOException e) {
            throw new FileSendException(Kind.UNKNOWN, "올라갔는지 목록에서 확인할 수 없습니다. " + describe(client, e));
        } finally {
            disconnect(client);
        }
    }

    /** 목록을 온전히 읽었는데 파일이 없을 때만 빈 값. FTPClient는 아래 두 경우를 예외 없이 넘겨, 그대로 믿으면 다시 올리게 된다. */
    private static OptionalLong findSize(FTPClient client, String fileName) throws IOException {
        // 읽지 못한 줄은 null로 온다. 기본 필터는 이 줄을 알리지 않고 뺀다.
        FTPFile[] found = client.listFiles(null, file -> file == null || file.getName().equals(fileName));
        // 목록 조회를 거부당하거나 받다가 끊겨도 받은 데까지만 돌려준다.
        if (!FTPReply.isPositiveCompletion(client.getReplyCode())) {
            throw new IOException("목록을 조회할 수 없습니다.");
        }
        boolean unreadable = false;
        for (FTPFile file : found) {
            if (file != null) {
                return OptionalLong.of(file.getSize());
            }
            unreadable = true;
        }
        if (unreadable) {
            throw new IOException("목록에 읽을 수 없는 줄이 있습니다.");
        }
        return OptionalLong.empty();
    }

    /** 결과가 이미 정해졌으므로 예외를 던지지 않는다. QUIT의 응답도 기다리지 않는다. */
    private static void disconnect(FTPClient client) {
        try {
            client.disconnect();
        } catch (IOException e) {
            LOG.warning("회계 FTP 연결을 닫지 못했습니다. " + describe(client, e));
        }
    }

    /** 예외 메시지와 서버의 응답 문장에는 주소나 계정이 들어갈 수 있어 종류와 코드만 옮긴다. */
    private static String describe(FTPClient client, IOException e) {
        return "(" + e.getClass().getSimpleName() + ", 마지막 응답 코드 " + client.getReplyCode() + ")";
    }

    private static int millis(Duration duration) {
        return (int) Math.min(duration.toMillis(), Integer.MAX_VALUE);
    }
}
