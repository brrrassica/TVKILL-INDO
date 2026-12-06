/*
 * Copyright (C) 2026 TVKILL-INDO contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package tech.alatcerdas.tvkillindo;

import static org.junit.Assert.assertArrayEquals;

import org.junit.Test;

public class PatternTest {
    @Test
    public void convertsDivisorCarrierFrequencyExactly() {
        int[] converted = Pattern.convert(new int[]{1, 2, 3}, 38461);
        // 1_000_000 / 38461 ≈ 26.001 µs per period.
        assertArrayEquals(new int[]{26, 52, 78}, converted);
    }

    @Test
    public void roundsEachEntryForNonDivisorCarrierFrequency() {
        // 1_000_000 / 56_000 ≈ 17.857 µs per period; 31 periods ≈ 553.57 µs.
        int[] converted = Pattern.convert(new int[]{1, 10, 31}, 56000);
        assertArrayEquals(new int[]{18, 179, 554}, converted);
    }
}
