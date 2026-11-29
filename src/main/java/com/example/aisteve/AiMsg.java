package com.example.aisteve;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Один универсальный пакет мода: kind = тип сообщения, data = текст/JSON. */
public record AiMsg(String kind, String data) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<AiMsg> TYPE =
            new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("aisteve", "msg"));

    public static final StreamCodec<ByteBuf, AiMsg> CODEC = StreamCodec.composite(
            ByteBufCodecs.stringUtf8(256), AiMsg::kind,
            ByteBufCodecs.stringUtf8(30000), AiMsg::data,
            AiMsg::new);

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() { return TYPE; }
}
