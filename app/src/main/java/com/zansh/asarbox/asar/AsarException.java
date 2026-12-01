package com.zansh.asarbox.asar;

/**
 * asar 无法读取时抛出。message 直接面向用户，说明原因。
 */
public class AsarException extends Exception {

    public AsarException(String message) {
        super(message);
    }

    public AsarException(String message, Throwable cause) {
        super(message, cause);
    }
}
