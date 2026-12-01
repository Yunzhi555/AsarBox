package com.zansh.asarbox.asar;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * asar 文件树中的一个节点：目录或文件。
 * 文件数据位置 = 归档 dataOffset + offset，长度 size。
 */
public final class AsarEntry {

    /** 相对归档根的路径，使用 '/' 分隔；根目录为 "" */
    public final String path;
    public final boolean isDir;

    private long size;
    private long offset = -1;
    private boolean unpacked;
    private boolean executable;
    private String link;

    private final Map<String, AsarEntry> children = new LinkedHashMap<>();

    AsarEntry(String path, boolean isDir) {
        this.path = path;
        this.isDir = isDir;
    }

    void setFileInfo(long size, long offset, boolean unpacked, boolean executable, String link) {
        this.size = size;
        this.offset = offset;
        this.unpacked = unpacked;
        this.executable = executable;
        this.link = link;
    }

    void putChild(String name, AsarEntry child) {
        children.put(name, child);
    }

    public long size() {
        return size;
    }

    public long offset() {
        return offset;
    }

    public boolean isUnpacked() {
        return unpacked;
    }

    public boolean isExecutable() {
        return executable;
    }

    public String link() {
        return link;
    }

    public Map<String, AsarEntry> children() {
        return Collections.unmodifiableMap(children);
    }

    public AsarEntry child(String name) {
        return children.get(name);
    }

    public String name() {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }
}
