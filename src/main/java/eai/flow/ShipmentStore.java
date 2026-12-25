package eai.flow;

import eai.model.Shipment;

/** 운송 DB. 모든 메서드는 내 지원자 키의 배송만 다룬다. */
public interface ShipmentStore extends AutoCloseable {

    enum InsertResult {
        SAVED, ALREADY_SAVED
    }

    /** 저장하고 커밋한다. 내용까지 같은 배송이 이미 있으면 ALREADY_SAVED. 내용이 다르면 DUPLICATE_KEY 오류. */
    InsertResult insert(Shipment shipment) throws StoreException;

    /** 어떤 예외도 던지지 않는다. */
    @Override
    void close();
}
