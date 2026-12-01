package com.murmwick;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

final class AccountAvatar {
    static final int MAX_BYTES = 10 * 1024;
    static final int MAX_ENCODED_CHARS = ((MAX_BYTES + 2) / 3) * 4;
    private static final int SIZE = 128;

    static byte[] decode(JsonNode value) throws StorageFailure {
        if (value.isNull()) return null;
        if (!value.isTextual() || value.textValue().length() > MAX_ENCODED_CHARS) throw invalid();
        try {
            byte[] bytes = Base64.getDecoder().decode(value.textValue());
            if (bytes.length == 0 || bytes.length > MAX_BYTES) throw invalid();
            var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                reader.setInput(input, true, true);
                if (reader.getWidth(0) != SIZE || reader.getHeight(0) != SIZE) throw invalid();
                var output = new ByteArrayOutputStream();
                try (var target = new MemoryCacheImageOutputStream(output)) {
                    if (!ImageIO.write(reader.read(0), "JPEG", target)) throw invalid();
                }
                if (output.size() > MAX_BYTES) throw invalid();
                return output.toByteArray();
            } finally { reader.dispose(); }
        } catch (IllegalArgumentException | IOException failure) { throw invalid(); }
    }

    static void replace(Connection connection,long user,String generation,byte[] image) throws SQLException,StorageFailure {
        try (var delete = connection.prepareStatement("DELETE FROM murmwick_account_avatars WHERE user_id=? AND owner_generation=?")) {
            delete.setLong(1,user);delete.setString(2,generation);delete.executeUpdate();
        }
        if (image == null) return;
        try (var insert = connection.prepareStatement("INSERT INTO murmwick_account_avatars (user_id,owner_generation,jpeg) SELECT id,generation,? FROM users WHERE id=? AND generation=? AND active=1")) {
            insert.setBytes(1,image);insert.setLong(2,user);insert.setString(3,generation);
            if (insert.executeUpdate()!=1) throw new StorageFailure(409,"ACCOUNT_CHANGED","账户已在另一个标签页更改，请刷新后重试。");
        }
    }

    private static StorageFailure invalid() {
        return new StorageFailure(400, "INVALID_AVATAR", "无法读取这张头像，请选择其他图片。");
    }
    private AccountAvatar() { }
}
