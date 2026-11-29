package com.example.aisteve;

import com.google.gson.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

import java.nio.file.Files;
import java.nio.file.Path;

public class AiSteveMod implements ModInitializer {
    public static final String ID = "aisteve";
    public static final EntityType<AiSteveEntity> AI_STEVE = register();

    // настройки сервера (файл config/aisteve-server.json)
    public static boolean allowAttackPlayers = true;  // можно ли Стиву бить игроков
    public static boolean allowCommands = true;       // можно ли выполнять команды (с правами того, кто просит)
    public static int maxSteps = 24;                  // максимум шагов в одном плане

    private static EntityType<AiSteveEntity> register() {
        Identifier id = Identifier.fromNamespaceAndPath(ID, "ai_steve");
        return Registry.register(BuiltInRegistries.ENTITY_TYPE, id,
                EntityType.Builder.of(AiSteveEntity::new, MobCategory.MISC)
                        .sized(0.6f, 1.8f)
                        .build(ResourceKey.create(Registries.ENTITY_TYPE, id)));
    }

    @Override
    public void onInitialize() {
        FabricDefaultAttributeRegistry.register(AI_STEVE, AiSteveEntity.createAttributes());
        loadServerConfig();
        PayloadTypeRegistry.playC2S().register(AiMsg.TYPE, AiMsg.CODEC);
        PayloadTypeRegistry.playS2C().register(AiMsg.TYPE, AiMsg.CODEC);
        ServerHandler.init();
    }

    private static void loadServerConfig() {
        Path p = FabricLoader.getInstance().getConfigDir().resolve("aisteve-server.json");
        try {
            if (Files.exists(p)) {
                JsonObject o = JsonParser.parseString(Files.readString(p)).getAsJsonObject();
                if (o.has("allowAttackPlayers")) allowAttackPlayers = o.get("allowAttackPlayers").getAsBoolean();
                if (o.has("allowCommands")) allowCommands = o.get("allowCommands").getAsBoolean();
                if (o.has("maxSteps")) maxSteps = Math.max(1, Math.min(100, o.get("maxSteps").getAsInt()));
            } else {
                JsonObject o = new JsonObject();
                o.addProperty("allowAttackPlayers", allowAttackPlayers);
                o.addProperty("allowCommands", allowCommands);
                o.addProperty("maxSteps", maxSteps);
                Files.createDirectories(p.getParent());
                Files.writeString(p, new GsonBuilder().setPrettyPrinting().create().toJson(o));
            }
        } catch (Exception ignored) {}
    }
}
