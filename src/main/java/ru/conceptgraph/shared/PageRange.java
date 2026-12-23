package ru.conceptgraph.shared;

/** UTF-16 range [start, end) in extracted text. The list position gives the physical page number. */
public record PageRange(int start, int end) {
}
