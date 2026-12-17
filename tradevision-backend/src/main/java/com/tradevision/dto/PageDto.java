package com.tradevision.dto;

import java.util.List;

/** One page of a list: page numbers start at 0. */
public record PageDto<T>(List<T> items, int page, int size, long total) {
    public static final int SIZE = 20;
}
