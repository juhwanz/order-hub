package eai.config;

/** 설정이 잘못되어 프로그램을 시작할 수 없다. 메시지에 설정값을 넣지 않는다. */
public class ConfigException extends Exception {

    public ConfigException(String message) {
        super(message);
    }
}
