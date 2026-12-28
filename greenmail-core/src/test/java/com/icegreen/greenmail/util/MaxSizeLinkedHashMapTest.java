package com.icegreen.greenmail.util;

import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class MaxSizeLinkedHashMapTest {
    private static final int TEST_MAX_SIZE = 8;

    @Test
    public void shouldRejectZeroMaxSize() {
        assertThatThrownBy(() -> new MaxSizeLinkedHashMap<>(0))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("The maxSize must be greater than 0: 0");
    }

    @Test
    public void shouldRejectLessThanZeroMaxSize() {
        assertThatThrownBy(() -> new MaxSizeLinkedHashMap<>(-1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("The maxSize must be greater than 0: -1");
    }

    @Test
    public void shouldNotExceedMaxSize() {
        MaxSizeLinkedHashMap<Integer, Integer> map = new MaxSizeLinkedHashMap<>(TEST_MAX_SIZE);
        // When
        for (int i = 0; i < TEST_MAX_SIZE * 2; i++) {
            map.put(i, i);
        }

        // Then
        assertThat(map).hasSize(TEST_MAX_SIZE);
    }
}
