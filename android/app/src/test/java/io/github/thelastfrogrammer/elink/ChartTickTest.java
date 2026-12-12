package io.github.thelastfrogrammer.elink;

import static org.junit.Assert.*;
import org.junit.Test;

public class ChartTickTest {
    @Test public void endpointTimesStayInsideTheCanvas() {
        assertEquals(23f, ChartView.tickCenter(0, 46, 240, 0), 0f);
        assertEquals(217f, ChartView.tickCenter(232, 46, 240, 0), 0f);
    }

    @Test public void enforceSpacingAfterClampingAndWithLargeFonts() {
        assertEquals(116f, ChartView.tickCenter(116, 52, 240, 90), 0f);
        assertTrue(Float.isNaN(ChartView.tickCenter(116, 60, 240, 90)));
        assertTrue(Float.isNaN(ChartView.tickCenter(240, 46, 240, 195)));
        assertTrue(Float.isNaN(ChartView.tickCenter(20, 60, 40, 0)));
    }
}
