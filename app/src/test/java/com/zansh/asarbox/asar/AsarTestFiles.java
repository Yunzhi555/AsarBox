package com.zansh.asarbox.asar;

import org.json.JSONObject;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

/**
 * 测试辅助：构造最小可读的 asar 文件。
 */
public final class AsarTestFiles {

    private AsarTestFiles() {
    }

    public static File buildAsar(TemporaryFolder tmp, String name, Map<String, byte[]> files,
                                 Set<String> unpacked) throws Exception {
        JSONObject rootFiles = new JSONObject();
        long offset = 0;

        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            String[] segs = e.getKey().split("/");
            JSONObject dir = rootFiles;
            for (int i = 0; i < segs.length - 1; i++) {
                JSONObject node = dir.optJSONObject(segs[i]);
                if (node == null) {
                    node = new JSONObject();
                    node.put("files", new JSONObject());
                    dir.put(segs[i], node);
                }
                dir = node.getJSONObject("files");
            }
            JSONObject fileNode = new JSONObject();
            fileNode.put("size", e.getValue().length);
            if (unpacked.contains(e.getKey())) {
                fileNode.put("unpacked", true);
            } else {
                fileNode.put("offset", String.valueOf(offset));
                offset += e.getValue().length;
            }
            dir.put(segs[segs.length - 1], fileNode);
        }

        JSONObject root = new JSONObject();
        root.put("files", rootFiles);

        byte[] json = root.toString().getBytes(StandardCharsets.UTF_8);
        int padded = (json.length + 3) & ~3;
        int payloadSize = 4 + padded;
        int headerPickleSize = 4 + payloadSize;
        int dataSize = 0;
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if (!unpacked.contains(e.getKey())) dataSize += e.getValue().length;
        }

        ByteBuffer headerPickle = ByteBuffer.allocate(headerPickleSize)
                .order(ByteOrder.LITTLE_ENDIAN);
        headerPickle.putInt(payloadSize);
        headerPickle.putInt(json.length);
        headerPickle.put(json);

        ByteBuffer all = ByteBuffer.allocate(8 + headerPickleSize + dataSize)
                .order(ByteOrder.LITTLE_ENDIAN);
        all.putInt(4);
        all.putInt(headerPickleSize);
        all.put(headerPickle.array());
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if (!unpacked.contains(e.getKey())) all.put(e.getValue());
        }

        File out = new File(tmp.getRoot(), name);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(all.array());
        }
        return out;
    }
}
