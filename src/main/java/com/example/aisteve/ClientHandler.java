package com.example.aisteve;

import com.google.gson.*;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Клиентская часть. Ключ API остаётся у игрока: запрос к ИИ делает клиент, сервер только выполняет проверенный план. */
public class ClientHandler {
    public static Provider provider = Provider.GEMINI;
    public static String apiKey = "";   // ключ хранится только в памяти, на диск не пишется
    public static String model = provider.defaultModel;
    public static String baseUrl = provider.defaultUrl;
    public static Identifier skin = null;
    public static String skinPath = "";
    static volatile boolean linked = false; // есть ли у нас живой Стив на сервере
    static final List<String[]> history = Collections.synchronizedList(new ArrayList<>());
    static KeyMapping OPEN;

    public static void init() {
        loadConfig();
        if (!skinPath.isEmpty()) {
            String err = loadSkin(skinPath);
            if (err != null) skinPath = "";
        }
        OPEN = new KeyMapping("key.aisteve.open", InputConstants.KEY_Q, KeyMapping.Category.MISC);
        net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper.registerKeyBinding(OPEN);
        net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry.register(AiSteveMod.AI_STEVE, AiSteveRenderer::new);
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (OPEN.consumeClick())
                if (client.screen == null) client.setScreen(new ApiKeyScreen());
        });

        ClientPlayNetworking.registerGlobalReceiver(AiMsg.TYPE, (msg, ctx) -> onServerMessage(msg));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> { linked = false; history.clear(); });

        // Когда Стив есть — сообщение уходит ему (false = не отправлять в общий чат)
        net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
            if (!linked) return true;
            chat("<Ты> " + message);
            if (apiKey.isEmpty() && provider != Provider.OPENAI) {
                chat("Сначала введи API-ключ (клавиша Q).");
                return false;
            }
            ClientPlayNetworking.send(new AiMsg("chat", message));
            return false;
        });
    }

    // ---------------------------------------------------------------- настройки и скин

    static Path cfg() { return Minecraft.getInstance().gameDirectory.toPath().resolve("config/aisteve.json"); }

    static void loadConfig() {
        try {
            JsonObject o = JsonParser.parseString(Files.readString(cfg())).getAsJsonObject();
            provider = Provider.valueOf(o.get("provider").getAsString());
            model = o.get("model").getAsString();
            baseUrl = o.get("baseUrl").getAsString();
            if (o.has("skin")) skinPath = o.get("skin").getAsString();
        } catch (Exception ignored) {}
    }

    public static void saveConfig() {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("provider", provider.name());
            o.addProperty("model", model);
            o.addProperty("baseUrl", baseUrl);
            o.addProperty("skin", skinPath);
            Files.createDirectories(cfg().getParent());
            Files.writeString(cfg(), o.toString());
        } catch (Exception ignored) {}
    }

    /** Загружает PNG-скин 64x64. Возвращает null при успехе или текст ошибки. */
    public static String loadSkin(String path) {
        try {
            Path pth = Path.of(path.trim().replace("\"", ""));
            if (!Files.exists(pth)) return "Файл не найден: " + pth;
            NativeImage img;
            try (InputStream in = Files.newInputStream(pth)) {
                img = NativeImage.read(in);
            }
            if (img.getWidth() != 64 || img.getHeight() != 64) {
                int w = img.getWidth(), h = img.getHeight();
                img.close();
                return "Скин должен быть 64x64, а у файла " + w + "x" + h;
            }
            Identifier id = Identifier.fromNamespaceAndPath(AiSteveMod.ID, "custom_skin");
            final NativeImage image = img;
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                mc.getTextureManager().register(id, new DynamicTexture(() -> "aisteve_skin", image));
                skin = id;
            });
            skinPath = pth.toString();
            return null;
        } catch (Exception e) {
            return "Не удалось загрузить скин: " + e.getMessage();
        }
    }

    // ---------------------------------------------------------------- команды серверу

    static void chat(String s) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> mc.gui.getChat().addMessage(Component.literal(s)));
    }

    public static void spawn() {
        if (Minecraft.getInstance().player == null) { chat("Сначала зайди в мир."); return; }
        if (!ClientPlayNetworking.canSend(AiMsg.TYPE)) {
            chat("На этом сервере не установлен мод AI Steve.");
            return;
        }
        history.clear();
        ClientPlayNetworking.send(new AiMsg("spawn", ""));
    }

    public static void removeSteve() {
        if (Minecraft.getInstance().player == null) return;
        if (ClientPlayNetworking.canSend(AiMsg.TYPE)) ClientPlayNetworking.send(new AiMsg("remove", ""));
        linked = false;
    }

    // ---------------------------------------------------------------- сообщения от сервера

    static void onServerMessage(AiMsg msg) {
        switch (msg.kind()) {
            case "linked" -> linked = msg.data().equals("1");
            case "ctx" -> {
                try {
                    JsonObject o = JsonParser.parseString(msg.data()).getAsJsonObject();
                    ask(o.get("text").getAsString(), o.get("ctx").getAsString());
                } catch (Exception e) {
                    chat("Ошибка мода: " + e);
                }
            }
            default -> {}
        }
    }

    /** Спрашивает ИИ (с клиента, ключ не уходит на сервер) и отправляет серверу готовый план. */
    static void ask(String text, String ctx) {
        history.add(new String[]{"user", text});
        while (history.size() > 12) history.remove(0);
        var cfg = new LlmClient.Config(provider, apiKey, model, baseUrl);
        chat("<AI Steve> думаю...");
        LlmClient.ask(cfg, new ArrayList<>(history), ctx).thenAccept(json -> {
            try {
                String say = (json.has("say") && json.get("say").isJsonPrimitive()) ? json.get("say").getAsString() : "...";
                history.add(new String[]{"assistant", json.toString()});
                chat("<AI Steve> " + say);
                if (json.has("plan") && json.get("plan").isJsonArray() && json.getAsJsonArray("plan").size() > 0) {
                    String plan = json.getAsJsonArray("plan").toString();
                    Minecraft.getInstance().execute(() -> {
                        if (ClientPlayNetworking.canSend(AiMsg.TYPE)) ClientPlayNetworking.send(new AiMsg("plan", plan));
                    });
                }
            } catch (Exception ex) {
                chat("Ошибка мода: " + ex);
            }
        }).exceptionally(ex -> { chat("Ошибка: " + ex); return null; });
    }
}
