package eai.flow;

/**
 * 회계 파일을 올리지 못했거나, 올라갔는지 확인하지 못했다.
 * 원인 예외의 메시지에는 접속 주소가 들어갈 수 있어 원인 예외를 담지 않는다.
 */
public class FileSendException extends Exception {

    public enum Kind {
        /** 온전한 파일이 올라가지 않은 것이 확실하다. 새 이름으로 다시 올려도 된다. */
        NOT_COMPLETED,
        /** 올라갔는지 알 수 없다. 지울 수 없으므로 다시 올리지 않는다. */
        UNKNOWN
    }

    private final Kind kind;

    public FileSendException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
