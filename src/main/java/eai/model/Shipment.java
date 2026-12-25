package eai.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 배송. SHIPMENT_TB 한 행이다. */
public record Shipment(String shipmentId, String orderId, String itemId, String address) {

    /** 값이 다른 컬럼의 이름. 이력에 남기므로 값은 돌려주지 않는다. 이미 저장된 배송에는 빈 값(null)이 있을 수 있다. */
    public List<String> differentColumns(Shipment other) {
        List<String> columns = new ArrayList<>();
        if (!Objects.equals(orderId, other.orderId)) {
            columns.add("ORDER_ID");
        }
        if (!Objects.equals(itemId, other.itemId)) {
            columns.add("ITEM_ID");
        }
        if (!Objects.equals(address, other.address)) {
            columns.add("ADDRESS");
        }
        return columns;
    }

    /** record의 기본 toString은 주소까지 보여 준다. */
    @Override
    public String toString() {
        return "Shipment[" + shipmentId + "]";
    }
}
