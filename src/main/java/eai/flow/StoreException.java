package eai.flow;

/**
 * 주문 DB나 운송 DB를 쓰지 못했다.
 * 드라이버의 오류 메시지에는 SQL, 접속 주소, 저장하려던 이름과 주소가 들어갈 수 있어 원인 예외를 담지 않는다.
 */
public class StoreException extends Exception {

    public enum Kind {
        /** 접속하지 못했거나, 연결이 끊겼거나, 응답 시간을 넘겼다. */
        CONNECTION,
        DUPLICATE_KEY,
        /** 커밋을 요청한 뒤 오류가 나서 저장됐는지 알 수 없다. */
        COMMIT_UNKNOWN,
        OTHER
    }

    private final Kind kind;

    public StoreException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
