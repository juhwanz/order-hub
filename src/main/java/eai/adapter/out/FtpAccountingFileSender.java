package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.AccountingFileSender;
import eai.flow.FileSendException;
import eai.flow.FileSendException.Kind;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.logging.Logger;

/** 회계 FTP에 파일을 올린다. 응답이 아니라 목록에 있는 크기로 결과를 정한다. */
public final class FtpAccountingFileSender implements AccountingFileSender {

    private static final Logger LOG = Logger.getLogger(FtpAccountingFileSender.class.getName());

    private final AppConfig.Ftp ftp;
    private final AppConfig.Timeouts timeouts;

    public FtpAccountingFileSender(AppConfig.Ftp ftp, AppConfig.Timeouts timeouts) {
        this.ftp = ftp;
        this.timeouts = timeouts;
    }

    @Override
    public void send(String fileName, byte[] content) throws FileSendException {
        OptionalLong size;
        FTPClient client = new FTPClient();
        try {
            openDirectory(client);
            size = storeAndFindSize(client, fileName, content);
        } catch (IOException e) {
            throw new FileSendException(Kind.NOT_COMPLETED, "회계 FTP에 접속할 수 없습니다. " + describe(client, e));
        } finally {
            disconnect(client);
        }

        if (size.isEmpty()) {
            throw new FileSendException(Kind.NOT_COMPLETED, "올린 파일이 목록에 없습니다.");
        }
        if (size.getAsLong() != content.length) {
            throw new FileSendException(Kind.NOT_COMPLETED, "올린 파일의 크기가 다릅니다. 보낸 크기: "
                    + content.length + ", 목록의 크기: " + size.getAsLong());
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
        boolean ready = FTPReply.isPositiveCompletion(client.getReplyCode())
                && client.login(ftp.user(), ftp.password())
                && client.setFileType(FTP.BINARY_FILE_TYPE)
                && client.changeWorkingDirectory(ftp.directory());
        if (!ready) {
            throw new IOException("FTP 서버가 거부했습니다.");
        }
    }

    /** 전송을 시작한 뒤에는 오류가 나도 올라갔을 수 있다. IOException을 던지지 않고 반드시 목록으로 확인한다. */
    private OptionalLong storeAndFindSize(FTPClient client, String fileName, byte[] content)
            throws FileSendException {
        try {
            // 거부당했으면 false지만, 그때도 목록이 결과를 알려 준다.
            client.storeFile(fileName, new ByteArrayInputStream(content));
            return findSize(client, fileName);
        } catch (IOException e) {
            LOG.warning("회계 FTP 연결에 문제가 생겨 새로 연결해 확인합니다. " + describe(client, e));
        }

        // 쓰던 연결은 끊겼거나, 늦게 온 응답을 다음 명령의 답으로 읽을 수 있다.
        FTPClient another = new FTPClient();
        try {
            openDirectory(another);
            return findSize(another, fileName);
        } catch (IOException e) {
            throw new FileSendException(Kind.UNKNOWN, "올라갔는지 목록에서 확인할 수 없습니다. " + describe(another, e));
        } finally {
            disconnect(another);
        }
    }

    /** 파일이 없는 것이 확실할 때만 빈 값. FTPClient는 아래 두 경우를 예외 없이 넘겨, 그대로 믿으면 다시 올리게 된다. */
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
