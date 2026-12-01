package com.zansh.asarbox.save;

/** 存档格式无法识别 / 不支持。 */
public class SaveException extends Exception {

    public SaveException(String message) {
        super(message);
    }
}
