package eai.history;

/** 이력 DB를 쓸 수 없다. 메시지에 SQL이나 기록하려던 값을 넣지 않는다. */
public class HistoryException extends Exception {

    public HistoryException(String message, Throwable cause) {
        super(message, cause);
    }
}
