package eai.transform;

/** 본문 전체를 주문 XML로 읽을 수 없다. 메시지에 본문 내용을 넣지 않는다. */
public class InvalidXmlException extends Exception {

    public InvalidXmlException(String message) {
        super(message);
    }
}
