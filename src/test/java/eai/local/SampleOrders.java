package eai.local;

import java.nio.charset.Charset;

/**
 * 실제 샘플과 특징만 같은 가짜 주문 XML. 이름과 주소는 모두 만든 값이다.
 * 주문자 15명 중 4명은 상품이 없고, 상품 70건 중 7건은 주문자가 없다.
 */
public final class SampleOrders {

    static final int HEADERS = 15;
    static final int ITEMS = 70;

    private static final int BUYERS = 11;
    private static final String[] PRODUCTS = {"티셔츠", "청바지", "운동화", "모자", "양말"};

    private SampleOrders() {
    }

    public static byte[] eucKr() {
        return xml().getBytes(Charset.forName("EUC-KR"));
    }

    private static String xml() {
        StringBuilder xml = new StringBuilder();
        int item = 0;
        for (int header = 1; header <= HEADERS; header++) {
            appendHeader(xml, header);
            while (item < ITEMS * header / HEADERS) {
                appendItem(xml, item++);
            }
        }
        return xml.toString();
    }

    private static void appendHeader(StringBuilder xml, int number) {
        xml.append("""
                <HEADER>
                    <USER_ID>USER%02d</USER_ID>
                    <NAME>가상고객%02d</NAME>
                    <ADDRESS>가상시 연습구 테스트로 %d</ADDRESS>
                </HEADER>
                """.formatted(number, number, number));
    }

    private static void appendItem(StringBuilder xml, int index) {
        // 10건마다 1건은 주문자가 없다. 나머지는 바로 앞 HEADER가 아닌 다른 주문자의 상품부터 시작한다.
        boolean orphan = index % 10 == 9;
        String userId = orphan ? "USER99" : "USER%02d".formatted((index + 1) % BUYERS + 1);
        xml.append("""
                <ITEM>
                    <USER_ID>%s</USER_ID>
                    <ITEM_ID>ITEM%02d</ITEM_ID>
                    <ITEM_NAME>%s</ITEM_NAME>
                    <PRICE>%d</PRICE>
                </ITEM>
                """.formatted(userId, index + 1, PRODUCTS[index % PRODUCTS.length], 10000 + index * 100));
    }
}
