package eai.setup;

/** 접속 정보를 받지 못했다. 메시지에 받은 값이나 입력한 값을 넣지 않는다. */
class SetupException extends Exception {

    SetupException(String message) {
        super(message);
    }

    SetupException(String message, Throwable cause) {
        super(message, cause);
    }
}
