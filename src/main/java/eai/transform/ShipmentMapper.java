package eai.transform;

import eai.model.Order;
import eai.model.Shipment;

/** 주문을 배송으로 바꾼다. */
public final class ShipmentMapper {

    private ShipmentMapper() {
    }

    /** 배송 ID를 주문 ID와 같게 한다. 같은 주문을 두 번 전달하면 SHIPMENT_TB의 PK가 막는다. */
    public static Shipment toShipment(Order order) {
        return new Shipment(order.orderId(), order.orderId(), order.content().itemId(), order.content().address());
    }
}
