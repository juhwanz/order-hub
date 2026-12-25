package eai.flow;

import eai.model.Shipment;

/** 진짜 배송 저장소에 그대로 넘긴다. 테스트에서 저장 앞뒤에 오류를 끼워 넣는다. */
public class WrappedShipments implements ShipmentStore {
    private final ShipmentStore store;

    public WrappedShipments(ShipmentStore store) {
        this.store = store;
    }

    @Override
    public InsertResult insert(Shipment shipment) throws StoreException {
        return store.insert(shipment);
    }

    @Override
    public void close() {
        store.close();
    }
}
