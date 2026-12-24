package eai.flow;

/** 연결을 하나 열어 저장소를 만든다. 요청이나 실행 한 번마다 열고 닫는다. */
public interface StoreFactory<T extends AutoCloseable> {

    T open() throws StoreException;
}
