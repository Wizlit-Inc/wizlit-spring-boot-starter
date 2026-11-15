package com.wizlit.starter.error;

import java.security.SecureRandom;

public final class ErrorTraceIdGenerator {
    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private ErrorTraceIdGenerator() {}

    public static String generate() {
        char[] buf = new char[10];
        buf[0] = 'E';
        buf[1] = 'R';
        buf[2] = 'R';
        buf[3] = '-';
        int randBits = RANDOM.nextInt();
        for (int i = 0; i < 6; i++) {
            buf[4 + i] = ALPHABET[(randBits >>> (i * 5)) & 31];
        }
        return new String(buf);
    }
}
