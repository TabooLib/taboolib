package taboolib.module.porticus.common;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 通讯信息数据包读取工具
 *
 * @author 坏黑
 * @since 2020-10-15
 */
public class MessageReader {

    private static final MessageReader DEFAULT = new MessageReader();

    private final Cache<String, Message> queueMessages = CacheBuilder.newBuilder()
            .expireAfterWrite(10, TimeUnit.SECONDS)
            .build();

    public Message readPacket(byte[] packet) throws IOException {
        return readPacket(new String(packet, StandardCharsets.UTF_8));
    }

    public Message readPacket(String packet) {
        JsonObject json = new JsonParser().parse(packet).getAsJsonObject();
        String uidStr = json.get("uid").getAsString();
        Message message;
        try {
            message = queueMessages.get(uidStr, Message::new);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
        message.getMessages().add(new MessagePacket(
                UUID.fromString(uidStr),
                json.get("data").getAsString(),
                json.get("index").getAsInt(),
                json.get("total").getAsInt()
        ));
        if (message.isCompleted()) {
            queueMessages.invalidate(uidStr);
        }
        return message;
    }

    public void clear() {
        queueMessages.invalidateAll();
    }

    /**
     * 将通讯数据读取为数据包
     *
     * @param packet 通讯数据（未经过处理的原始内容）
     */
    public static Message read(byte[] packet) throws IOException {
        return DEFAULT.readPacket(packet);
    }

    /**
     * 通过通讯数据读取为数据包
     *
     * @param packet 通讯数据（未经过处理的原始内容）
     */
    public static Message read(String packet) {
        return DEFAULT.readPacket(packet);
    }
}
