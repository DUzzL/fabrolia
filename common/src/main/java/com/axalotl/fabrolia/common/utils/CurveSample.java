package com.axalotl.fabrolia.common.utils;

/** The value of a timeline's curve and the tick it was taken for, published as one object. */
public record CurveSample<T>(int tick, T value) {
}
