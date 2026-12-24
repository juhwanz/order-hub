package eai.transform;

import eai.local.SampleOrders;
import eai.model.OrderContent;
import eai.transform.AssembledOrders.Excluded;
import eai.transform.AssembledOrders.InvalidHeader;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderAssemblerTest {

    private static final String HONG = header("U1", "홍길동", "서울");
    private static final String SHIRT = item("U1", "I1", "티셔츠", "20000");
    private static final OrderContent HONG_SHIRT = new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000");

    @Test
    void 샘플은_정상_63건_제외_7건_상품_없는_주문자_4명이다() throws Exception {
        AssembledOrders result = OrderAssembler.assemble(OrderXmlParser.parse(SampleOrders.eucKr()));

        assertEquals(63, result.orders().size());
        assertEquals(7, result.excluded().size());
        assertTrue(result.excluded().stream().allMatch(e -> e.reason().equals("주문자 정보가 없습니다.")));
        assertEquals(List.of("USER12", "USER13", "USER14", "USER15"), result.usersWithoutItem());
        assertEquals(List.of(), result.invalidHeaders());
    }

    @Test
    void 나온_순서가_아니라_USER_ID로_연결하고_상품_순서를_지킨다() throws Exception {
        AssembledOrders result = assemble(
                item("U2", "I2", "모자", "5000") + HONG + SHIRT + header("U2", "김철수", "부산"));

        assertEquals(List.of(new OrderContent("U2", "I2", "김철수", "부산", "모자", "5000"), HONG_SHIRT), result.orders());
        assertEquals(List.of(), result.excluded());
        assertEquals(List.of(), result.usersWithoutItem());
    }

    @Test
    void 같은_상품이_여러_번_나오면_각각_주문이다() throws Exception {
        assertEquals(List.of(HONG_SHIRT, HONG_SHIRT), assemble(HONG + SHIRT + SHIRT).orders());
    }

    @Test
    void 항목이_잘못된_상품만_제외한다() throws Exception {
        assertExcluded("ITEM_NAME 값이 없습니다.", "I2", "<ITEM><USER_ID>U1</USER_ID><ITEM_ID>I2</ITEM_ID><PRICE>1</PRICE></ITEM>");
        assertExcluded("ITEM_NAME 값이 없습니다.", "I2", item("U1", "I2", "  ", "1"));
        assertExcluded("PRICE 항목이 두 번 이상 나옵니다.", "I2", item("U1", "I2", "모자", "1</PRICE><PRICE>1"));
        assertExcluded("ITEM_ID 값이 없습니다.", null, item("U1", "", "모자", "1"));
    }

    /** 본문이 EUC-KR이어도 숫자 문자 참조로는 어떤 글자든 들어올 수 있다. */
    @Test
    void EUC_KR로_쓸_수_없는_글자가_있으면_제외한다() throws Exception {
        String reason = "ITEM_NAME 값에 EUC-KR로 쓸 수 없는 글자가 있습니다.";
        assertExcluded(reason, "I2", item("U1", "I2", "Caf&#233;", "1"));
        assertExcluded(reason, "I2", item("U1", "I2", "&#128512;", "1"));
        assertEquals("똠", assemble(HONG + item("U1", "I2", "&#46624;", "1")).orders().getFirst().itemName());

        AssembledOrders badBuyer = assemble(header("U1", "Jos&#233;", "서울") + SHIRT);
        assertEquals(List.of(), badBuyer.orders());
        assertEquals("주문자 정보가 잘못되었습니다. NAME 값에 EUC-KR로 쓸 수 없는 글자가 있습니다.",
                badBuyer.invalidHeaders().getFirst().reason());
    }

    @Test
    void 길이는_글자가_아니라_UTF8_바이트로_센다() throws Exception {
        // 한글 한 글자는 3바이트다. 33글자와 영문 1글자가 정확히 100바이트다.
        String max = "가".repeat(33) + "a";
        assertEquals(max, assemble(HONG + item("U1", "I2", max, "1")).orders().getFirst().itemName());

        assertExcluded("ITEM_NAME 값이 100바이트를 넘습니다.", "I2", item("U1", "I2", max + "a", "1"));
    }

    @Test
    void 가격은_0_이상의_정수만_받는다() throws Exception {
        assertEquals("0", assemble(HONG + item("U1", "I2", "사은품", "0")).orders().getFirst().price());

        for (String price : List.of("-1", "+1", "1.5", "20,000", "1e3", "２０", "무료")) {
            assertExcluded("PRICE 값이 0 이상의 정수가 아닙니다.", "I2", item("U1", "I2", "모자", price));
        }
    }

    @Test
    void 주문자_정보가_잘못되면_그_주문자의_상품만_모두_제외한다() throws Exception {
        AssembledOrders result = assemble(HONG + SHIRT + header("U2", "", "부산")
                + item("U2", "I2", "모자", "1") + item("U2", "I3", "양말", "1"));

        assertEquals(List.of(HONG_SHIRT), result.orders());
        String reason = "주문자 정보가 잘못되었습니다. NAME 값이 없습니다.";
        assertEquals(List.of(new Excluded("U2", "I2", reason), new Excluded("U2", "I3", reason)), result.excluded());
        assertEquals(List.of(new InvalidHeader("U2", reason)), result.invalidHeaders());
    }

    @Test
    void USER_ID가_잘못된_상품은_주문자가_아니라_USER_ID를_이유로_제외한다() throws Exception {
        String twice = "U1</USER_ID><USER_ID>U1";
        String tooLong = "U".repeat(101);
        AssembledOrders result = assemble(HONG + SHIRT
                + item("", "I2", "모자", "1") + item(twice, "I3", "모자", "1") + item(tooLong, "I4", "모자", "1"));

        assertEquals(List.of(HONG_SHIRT), result.orders());
        assertEquals(List.of(
                new Excluded(null, "I2", "USER_ID 값이 없습니다."),
                new Excluded(null, "I3", "USER_ID 항목이 두 번 이상 나옵니다."),
                new Excluded(tooLong, "I4", "USER_ID 값이 100바이트를 넘습니다.")), result.excluded());
    }

    @Test
    void 잘못된_주문자_정보는_상품이_없어도_남긴다() throws Exception {
        String tooLong = "U".repeat(101);
        AssembledOrders result = assemble(HONG + SHIRT + header("", "김철수", "부산") + header("U2", "", "부산")
                + header(tooLong, "김철수", "부산") + header("U3", "가", "부산") + header("U3", "나", "부산"));

        assertEquals(List.of(HONG_SHIRT), result.orders());
        assertEquals(List.of(
                new InvalidHeader(null, "주문자 정보가 잘못되었습니다. USER_ID 값이 없습니다."),
                new InvalidHeader("U2", "주문자 정보가 잘못되었습니다. NAME 값이 없습니다."),
                new InvalidHeader(tooLong, "주문자 정보가 잘못되었습니다. USER_ID 값이 100바이트를 넘습니다."),
                new InvalidHeader("U3", "내용이 다른 주문자 정보가 여러 개 있습니다.")), result.invalidHeaders());
        assertEquals(List.of(), result.usersWithoutItem());
    }

    @Test
    void 주문자_정보의_USER_ID를_알_수_없으면_상품과_주문자_정보를_각각_남긴다() throws Exception {
        AssembledOrders result = assemble(header("", "홍길동", "서울") + SHIRT);

        assertEquals(List.of(new Excluded("U1", "I1", "주문자 정보가 없습니다.")), result.excluded());
        assertEquals(1, result.invalidHeaders().size());
        assertEquals(List.of(), result.usersWithoutItem());
    }

    @Test
    void 같은_주문자_정보가_내용까지_같으면_하나로_본다() throws Exception {
        AssembledOrders result = assemble(HONG + HONG + SHIRT);

        assertEquals(List.of(HONG_SHIRT), result.orders());
        assertEquals(List.of(), result.excluded());
    }

    @Test
    void 같은_주문자_정보의_내용이_다르면_어느_것도_고르지_않는다() throws Exception {
        String reason = "내용이 다른 주문자 정보가 여러 개 있습니다.";
        String moved = header("U1", "홍길동", "부산");
        String broken = header("U1", "홍길동", "");

        // 처음 것과 같은 정보가 다시 나와도 정상으로 돌아가지 않아야 한다.
        for (String headers : List.of(HONG + moved, HONG + moved + HONG, HONG + broken, broken + HONG)) {
            AssembledOrders result = assemble(headers + SHIRT);
            assertEquals(List.of(), result.orders());
            assertEquals(List.of(new Excluded("U1", "I1", reason)), result.excluded());
        }
    }

    @Test
    void 상품이_모두_제외된_주문자는_상품이_없는_주문자가_아니다() throws Exception {
        AssembledOrders result = assemble(HONG + item("U1", "I1", "모자", "무료"));

        assertEquals(1, result.excluded().size());
        assertEquals(List.of(), result.usersWithoutItem());
    }

    @Test
    void 이름과_주소는_문자열로_바꿔도_보이지_않는다() throws Exception {
        OrderXml xml = OrderXmlParser.parse((HONG + SHIRT).getBytes(Charset.forName("MS949")));

        for (Object value : List.of(xml, OrderAssembler.assemble(xml))) {
            assertFalse(value.toString().contains("홍길동"), value.toString());
            assertFalse(value.toString().contains("서울"), value.toString());
        }
    }

    /** 정상 상품과 함께 보내, 잘못된 상품만 빠지는지 확인한다. */
    private static void assertExcluded(String reason, String itemId, String badItem) throws Exception {
        AssembledOrders result = assemble(HONG + badItem + SHIRT);
        assertEquals(List.of(HONG_SHIRT), result.orders());
        assertEquals(List.of(new Excluded("U1", itemId, reason)), result.excluded());
    }

    private static AssembledOrders assemble(String xml) throws InvalidXmlException {
        return OrderAssembler.assemble(OrderXmlParser.parse(xml.getBytes(Charset.forName("MS949"))));
    }

    private static String header(String userId, String name, String address) {
        return "<HEADER><USER_ID>%s</USER_ID><NAME>%s</NAME><ADDRESS>%s</ADDRESS></HEADER>"
                .formatted(userId, name, address);
    }

    private static String item(String userId, String itemId, String itemName, String price) {
        return "<ITEM><USER_ID>%s</USER_ID><ITEM_ID>%s</ITEM_ID><ITEM_NAME>%s</ITEM_NAME><PRICE>%s</PRICE></ITEM>"
                .formatted(userId, itemId, itemName, price);
    }
}
