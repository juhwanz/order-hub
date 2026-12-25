package eai.flow;

/** 회계 FTP. */
public interface AccountingFileSender {

    /** 한 번 올리고 목록에서 크기를 확인한다. 크기가 같으면 정상 종료. 재시도는 AccountingFlow가 맡는다. */
    void send(String fileName, byte[] content) throws FileSendException;
}
