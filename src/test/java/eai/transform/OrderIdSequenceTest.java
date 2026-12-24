package eai.transform;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OrderIdSequenceTest {

    @Test
    void 처음에는_A001부터_만든다() {
        assertEquals(List.of("A001", "A002"), OrderIdSequence.after(null, 2));
    }

    @Test
    void A999_다음은_B001이다() {
        assertEquals(List.of("A999", "B001"), OrderIdSequence.after("A998", 2));
        assertEquals(List.of("B001"), OrderIdSequence.after("A999", 1));
    }

    @Test
    void Z999까지_쓰고_부족하면_하나도_주지_않는다() {
        assertEquals(List.of("Z998", "Z999"), OrderIdSequence.after("Z997", 2));
        assertEquals(List.of(), OrderIdSequence.after("Z997", 3));
        assertEquals(List.of(), OrderIdSequence.after("Z999", 1));
        assertEquals(26 * 999, OrderIdSequence.after(null, 26 * 999).size());
    }

    @Test
    void 예약한_범위의_번호를_다시_만든다() {
        assertEquals(List.of("A998", "A999", "B001"), OrderIdSequence.between("A998", "B001"));
        assertEquals(List.of("C010"), OrderIdSequence.between("C010", "C010"));
    }

    @Test
    void 숫자_모양이_다른_로캘에서도_같은_번호를_만든다() {
        Locale original = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("ar-EG"));
        try {
            assertEquals(List.of("A001"), OrderIdSequence.after(null, 1));
        } finally {
            Locale.setDefault(original);
        }
    }
}
