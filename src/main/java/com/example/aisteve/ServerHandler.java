package com.example.aisteve;

import com.google.gson.*;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Серверная часть: у каждого игрока свой Стив. Работает и в одиночке, и на сервере. */
public class ServerHandler {
    static final Map<UUID, UUID> STEVES = new ConcurrentHashMap<>();
    static final Set<String> ALLOWED = Set.of("goto", "goto_block", "come", "follow", "stay", "attack", "mine",
            "collect", "place", "break", "give", "wait", "say", "command");

    public static void init() {
        ServerPlayNetworking.registerGlobalReceiver(AiMsg.TYPE, (msg, ctx) -> onMessage(msg, ctx.player(), ctx.server()));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> remove(server, handler.getPlayer().getUUID()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> STEVES.clear());
    }

    static void onMessage(AiMsg m, ServerPlayer p, MinecraftServer server) {
        switch (m.kind()) {
            case "spawn" -> spawn(server, p);
            case "remove" -> {
                remove(server, p.getUUID());
                ServerPlayNetworking.send(p, new AiMsg("linked", "0"));
                p.sendSystemMessage(Component.literal("Стив убран."));
            }
            case "chat" -> chat(server, p, m.data());
            case "plan" -> plan(server, p, m.data());
            default -> {}
        }
    }

    static void spawn(MinecraftServer server, ServerPlayer p) {
        remove(server, p.getUUID()); // старый Стив этого игрока убирается
        ServerLevel level = (ServerLevel) p.level();
        AiSteveEntity s = AiSteveMod.AI_STEVE.create(level, EntitySpawnReason.COMMAND);
        if (s == null) return;
        s.owner = p.getUUID();
        s.setPos(p.getX() + 2, p.getY(), p.getZ());
        level.addFreshEntity(s);
        STEVES.put(p.getUUID(), s.getUUID());
        ServerPlayNetworking.send(p, new AiMsg("linked", "1"));
        p.sendSystemMessage(Component.literal("Стив заспавнен. Пиши в чат: «набери 10 дерева и принеси», «иди за мной», «убей мобов», «убей меня»..."));
    }

    static void remove(MinecraftServer server, UUID player) {
        UUID sid = STEVES.remove(player);
        if (sid == null) return;
        for (ServerLevel lvl : server.getAllLevels()) {
            Entity e = lvl.getEntity(sid);
            if (e != null) e.discard();
        }
    }

    static AiSteveEntity find(MinecraftServer server, UUID player) {
        UUID sid = STEVES.get(player);
        if (sid == null) return null;
        for (ServerLevel lvl : server.getAllLevels()) {
            Entity e = lvl.getEntity(sid);
            if (e instanceof AiSteveEntity s && s.isAlive()) return s;
        }
        STEVES.remove(player);
        return null;
    }

    /** Игрок написал в чат: отдаём клиенту описание мира, а он сам спрашивает ИИ (ключ остаётся у игрока). */
    static void chat(MinecraftServer server, ServerPlayer p, String text) {
        AiSteveEntity s = find(server, p.getUUID());
        if (s == null) {
            p.sendSystemMessage(Component.literal("Стива нет. Нажми Q и заспавни его."));
            ServerPlayNetworking.send(p, new AiMsg("linked", "0"));
            return;
        }
        if (text.length() > 500) text = text.substring(0, 500);
        JsonObject o = new JsonObject();
        o.addProperty("text", text);
        o.addProperty("ctx", s.describeWorld((ServerLevel) s.level(), p));
        ServerPlayNetworking.send(p, new AiMsg("ctx", o.toString()));
    }

    /** План от ИИ приходит с клиента — проверяем каждый шаг. */
    static void plan(MinecraftServer server, ServerPlayer p, String json) {
        AiSteveEntity s = find(server, p.getUUID());
        if (s == null) return;
        List<Step> steps = new ArrayList<>();
        try {
            JsonArray arr = JsonParser.parseString(json).getAsJsonArray();
            for (JsonElement el : arr) {
                if (steps.size() >= AiSteveMod.maxSteps) break;
                if (!el.isJsonObject()) continue;
                Step st = Step.from(el.getAsJsonObject());
                if (!ALLOWED.contains(st.type)) continue;
                if (st.type.equals("command") && !AiSteveMod.allowCommands) continue;
                st.count = Math.min(st.count, 512);
                st.sec = Math.min(st.sec, 120);
                st.block = cut(st.block, 64);
                st.target = cut(st.target, 64);
                st.text = cut(st.text, 256);
                if (!ok(st.x) || !ok(st.y) || !ok(st.z)) continue;
                steps.add(st);
            }
        } catch (Exception e) {
            return;
        }
        s.setPlan(steps);
    }

    static boolean ok(double v) { return !Double.isNaN(v) && Math.abs(v) < 3.0E7; }
    static String cut(String s, int n) { return s.length() > n ? s.substring(0, n) : s; }
}
