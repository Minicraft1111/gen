package com.mcpebridge.protocol.pe;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/**
 * Dual-era MCPE packet ID registry covering both:
 *   - MCPE 0.14.x (PocketMine p70, wrapper 0x8E, IDs 0x8F..0xC9)
 *   - MCPE 0.15.0–0.15.10 (PocketMine p84, wrapper 0xFE, IDs 0x01..0x3E)
 */
public final class PePacketIds {

    private PePacketIds() {
    }

    public static final int PROTOCOL_VERSION = 70;
    public static final int PROTOCOL_VERSION_015 = 84;

    public enum LogicalPacket {
        LOGIN,
        PLAY_STATUS,
        DISCONNECT,
        BATCH,
        TEXT,
        SET_TIME,
        START_GAME,
        ADD_PLAYER,
        REMOVE_PLAYER,
        ADD_ENTITY,
        REMOVE_ENTITY,
        ADD_ITEM_ENTITY,
        TAKE_ITEM_ENTITY,
        MOVE_ENTITY,
        MOVE_PLAYER,
        REMOVE_BLOCK,
        UPDATE_BLOCK,
        MOB_EQUIPMENT,
        MOB_ARMOR_EQUIPMENT,
        INTERACT,
        USE_ITEM,
        PLAYER_ACTION,
        ENTITY_EVENT,
        MOB_EFFECT,
        UPDATE_ATTRIBUTES,
        SET_ENTITY_DATA,
        SET_ENTITY_MOTION,
        SET_HEALTH,
        ANIMATE,
        RESPAWN,
        DROP_ITEM,
        CONTAINER_OPEN,
        CONTAINER_CLOSE,
        CONTAINER_SET_SLOT,
        CONTAINER_SET_DATA,
        CONTAINER_SET_CONTENT,
        CRAFTING_DATA,
        CRAFTING_EVENT,
        ADVENTURE_SETTINGS,
        BLOCK_ENTITY_DATA,
        CHANGE_DIMENSION,
        SET_PLAYER_GAMETYPE,
        PLAYER_LIST,
        SPAWN_EXPERIENCE_ORB,
        CLIENTBOUND_MAP_ITEM_DATA,
        MAP_INFO_REQUEST,
        FULL_CHUNK_DATA,
        REQUEST_CHUNK_RADIUS,
        CHUNK_RADIUS_UPDATE
    }

    // Legacy 0.14.x (p70) constants kept for readability and compatibility
    public static final int LOGIN_PACKET = 0x8F;
    public static final int PLAY_STATUS_PACKET = 0x90;
    public static final int DISCONNECT_PACKET = 0x91;
    public static final int BATCH_PACKET = 0x92;
    public static final int TEXT_PACKET = 0x93;
    public static final int SET_TIME_PACKET = 0x94;
    public static final int START_GAME_PACKET = 0x95;
    public static final int ADD_PLAYER_PACKET = 0x96;
    public static final int REMOVE_PLAYER_PACKET = 0x97;
    public static final int ADD_ENTITY_PACKET = 0x98;
    public static final int REMOVE_ENTITY_PACKET = 0x99;
    public static final int MOVE_ENTITY_PACKET = 0x9C;
    public static final int MOVE_PLAYER_PACKET = 0x9D;
    public static final int REMOVE_BLOCK_PACKET = 0x9E;
    public static final int UPDATE_BLOCK_PACKET = 0x9F;
    public static final int MOB_EQUIPMENT_PACKET = 0xA7;
    public static final int USE_ITEM_PACKET = 0xAA;
    public static final int PLAYER_ACTION_PACKET = 0xAB;
    public static final int SET_HEALTH_PACKET = 0xB0;
    public static final int ANIMATE_PACKET = 0xB2;
    public static final int RESPAWN_PACKET = 0xB3;
    public static final int CONTAINER_OPEN_PACKET = 0xB5;
    public static final int CONTAINER_CLOSE_PACKET = 0xB6;
    public static final int CONTAINER_SET_SLOT_PACKET = 0xB7;
    public static final int CONTAINER_SET_CONTENT_PACKET = 0xB9;
    public static final int CRAFTING_DATA_PACKET = 0xBA;
    public static final int CRAFTING_EVENT_PACKET = 0xBB;
    public static final int FULL_CHUNK_DATA_PACKET = 0xBF;
    public static final int PLAYER_LIST_PACKET = 0xC3;
    public static final int REQUEST_CHUNK_RADIUS_PACKET = 0xC8;
    public static final int CHUNK_RADIUS_UPDATE_PACKET = 0xC9;

    // 0.15.0–0.15.10 (p84) constants
    public static final int P84_LOGIN_PACKET = 0x01;
    public static final int P84_PLAY_STATUS_PACKET = 0x02;
    public static final int P84_DISCONNECT_PACKET = 0x05;
    public static final int P84_BATCH_PACKET = 0x06;
    public static final int P84_TEXT_PACKET = 0x07;
    public static final int P84_SET_TIME_PACKET = 0x08;
    public static final int P84_START_GAME_PACKET = 0x09;
    public static final int P84_ADD_PLAYER_PACKET = 0x0A;
    public static final int P84_ADD_ENTITY_PACKET = 0x0B;
    public static final int P84_REMOVE_ENTITY_PACKET = 0x0C;
    public static final int P84_MOVE_ENTITY_PACKET = 0x0F;
    public static final int P84_MOVE_PLAYER_PACKET = 0x10;
    public static final int P84_REMOVE_BLOCK_PACKET = 0x12;
    public static final int P84_UPDATE_BLOCK_PACKET = 0x13;
    public static final int P84_MOB_EQUIPMENT_PACKET = 0x1B;
    public static final int P84_USE_ITEM_PACKET = 0x1F;
    public static final int P84_PLAYER_ACTION_PACKET = 0x20;
    public static final int P84_SET_HEALTH_PACKET = 0x25;
    public static final int P84_ANIMATE_PACKET = 0x27;
    public static final int P84_RESPAWN_PACKET = 0x28;
    public static final int P84_CONTAINER_OPEN_PACKET = 0x2A;
    public static final int P84_CONTAINER_CLOSE_PACKET = 0x2B;
    public static final int P84_CONTAINER_SET_SLOT_PACKET = 0x2C;
    public static final int P84_CONTAINER_SET_CONTENT_PACKET = 0x2E;
    public static final int P84_CRAFTING_DATA_PACKET = 0x2F;
    public static final int P84_CRAFTING_EVENT_PACKET = 0x30;
    public static final int P84_FULL_CHUNK_DATA_PACKET = 0x34;
    public static final int P84_PLAYER_LIST_PACKET = 0x38;
    public static final int P84_REQUEST_CHUNK_RADIUS_PACKET = 0x3D;
    public static final int P84_CHUNK_RADIUS_UPDATE_PACKET = 0x3E;

    private static final EnumMap<LogicalPacket, Integer> MAP_014 = new EnumMap<>(LogicalPacket.class);
    private static final EnumMap<LogicalPacket, Integer> MAP_015 = new EnumMap<>(LogicalPacket.class);
    private static final Map<Integer, LogicalPacket> REV_014 = new HashMap<>();
    private static final Map<Integer, LogicalPacket> REV_015 = new HashMap<>();

    static {
        register(LogicalPacket.LOGIN, LOGIN_PACKET, P84_LOGIN_PACKET);
        register(LogicalPacket.PLAY_STATUS, PLAY_STATUS_PACKET, P84_PLAY_STATUS_PACKET);
        register(LogicalPacket.DISCONNECT, DISCONNECT_PACKET, P84_DISCONNECT_PACKET);
        register(LogicalPacket.BATCH, BATCH_PACKET, P84_BATCH_PACKET);
        register(LogicalPacket.TEXT, TEXT_PACKET, P84_TEXT_PACKET);
        register(LogicalPacket.SET_TIME, SET_TIME_PACKET, P84_SET_TIME_PACKET);
        register(LogicalPacket.START_GAME, START_GAME_PACKET, P84_START_GAME_PACKET);
        register(LogicalPacket.ADD_PLAYER, ADD_PLAYER_PACKET, P84_ADD_PLAYER_PACKET);
        register(LogicalPacket.REMOVE_PLAYER, REMOVE_PLAYER_PACKET, P84_REMOVE_ENTITY_PACKET);
        register(LogicalPacket.ADD_ENTITY, ADD_ENTITY_PACKET, P84_ADD_ENTITY_PACKET);
        register(LogicalPacket.REMOVE_ENTITY, REMOVE_ENTITY_PACKET, P84_REMOVE_ENTITY_PACKET);
        register(LogicalPacket.ADD_ITEM_ENTITY, 0x9A, 0x0D);
        register(LogicalPacket.TAKE_ITEM_ENTITY, 0x9B, 0x0E);
        register(LogicalPacket.MOVE_ENTITY, MOVE_ENTITY_PACKET, P84_MOVE_ENTITY_PACKET);
        register(LogicalPacket.MOVE_PLAYER, MOVE_PLAYER_PACKET, P84_MOVE_PLAYER_PACKET);
        register(LogicalPacket.REMOVE_BLOCK, REMOVE_BLOCK_PACKET, P84_REMOVE_BLOCK_PACKET);
        register(LogicalPacket.UPDATE_BLOCK, UPDATE_BLOCK_PACKET, P84_UPDATE_BLOCK_PACKET);
        register(LogicalPacket.MOB_EQUIPMENT, MOB_EQUIPMENT_PACKET, P84_MOB_EQUIPMENT_PACKET);
        register(LogicalPacket.MOB_ARMOR_EQUIPMENT, 0xA8, 0x1C);
        register(LogicalPacket.INTERACT, 0xA9, 0x1E);
        register(LogicalPacket.USE_ITEM, USE_ITEM_PACKET, P84_USE_ITEM_PACKET);
        register(LogicalPacket.PLAYER_ACTION, PLAYER_ACTION_PACKET, P84_PLAYER_ACTION_PACKET);
        register(LogicalPacket.ENTITY_EVENT, 0xA4, 0x18);
        register(LogicalPacket.MOB_EFFECT, 0xA5, 0x19);
        register(LogicalPacket.UPDATE_ATTRIBUTES, 0xA6, 0x1A);
        register(LogicalPacket.SET_ENTITY_DATA, 0xAD, 0x22);
        register(LogicalPacket.SET_ENTITY_MOTION, 0xAE, 0x23);
        register(LogicalPacket.SET_HEALTH, SET_HEALTH_PACKET, P84_SET_HEALTH_PACKET);
        register(LogicalPacket.ANIMATE, ANIMATE_PACKET, P84_ANIMATE_PACKET);
        register(LogicalPacket.RESPAWN, RESPAWN_PACKET, P84_RESPAWN_PACKET);
        register(LogicalPacket.DROP_ITEM, 0xB4, 0x29);
        register(LogicalPacket.CONTAINER_OPEN, CONTAINER_OPEN_PACKET, P84_CONTAINER_OPEN_PACKET);
        register(LogicalPacket.CONTAINER_CLOSE, CONTAINER_CLOSE_PACKET, P84_CONTAINER_CLOSE_PACKET);
        register(LogicalPacket.CONTAINER_SET_SLOT, CONTAINER_SET_SLOT_PACKET, P84_CONTAINER_SET_SLOT_PACKET);
        register(LogicalPacket.CONTAINER_SET_DATA, 0xB8, 0x2D);
        register(LogicalPacket.CONTAINER_SET_CONTENT, CONTAINER_SET_CONTENT_PACKET, P84_CONTAINER_SET_CONTENT_PACKET);
        register(LogicalPacket.CRAFTING_DATA, CRAFTING_DATA_PACKET, P84_CRAFTING_DATA_PACKET);
        register(LogicalPacket.CRAFTING_EVENT, CRAFTING_EVENT_PACKET, P84_CRAFTING_EVENT_PACKET);
        register(LogicalPacket.ADVENTURE_SETTINGS, 0xBC, 0x31);
        register(LogicalPacket.BLOCK_ENTITY_DATA, 0xBD, 0x32);
        register(LogicalPacket.CHANGE_DIMENSION, 0xC1, 0x36);
        register(LogicalPacket.SET_PLAYER_GAMETYPE, 0xC2, 0x37);
        register(LogicalPacket.PLAYER_LIST, PLAYER_LIST_PACKET, P84_PLAYER_LIST_PACKET);
        register(LogicalPacket.SPAWN_EXPERIENCE_ORB, 0xC5, 0x3A);
        register(LogicalPacket.CLIENTBOUND_MAP_ITEM_DATA, 0xC6, 0x3B);
        register(LogicalPacket.MAP_INFO_REQUEST, 0xC7, 0x3C);
        register(LogicalPacket.FULL_CHUNK_DATA, FULL_CHUNK_DATA_PACKET, P84_FULL_CHUNK_DATA_PACKET);
        register(LogicalPacket.REQUEST_CHUNK_RADIUS, REQUEST_CHUNK_RADIUS_PACKET, P84_REQUEST_CHUNK_RADIUS_PACKET);
        register(LogicalPacket.CHUNK_RADIUS_UPDATE, CHUNK_RADIUS_UPDATE_PACKET, P84_CHUNK_RADIUS_UPDATE_PACKET);
    }

    private static void register(LogicalPacket logical, int id014, int id015) {
        MAP_014.put(logical, id014);
        MAP_015.put(logical, id015);
        REV_014.putIfAbsent(id014, logical);
        REV_015.putIfAbsent(id015, logical);
    }

    public static int wireId(PeProtocolVersion version, LogicalPacket packet) {
        Integer id = (version == PeProtocolVersion.MCPE_0_14 ? MAP_014 : MAP_015).get(packet);
        if (id == null) {
            throw new IllegalArgumentException("Unmapped logical packet " + packet + " for " + version);
        }
        return id;
    }

    public static LogicalPacket decodeId(PeProtocolVersion version, int wireId) {
        return (version == PeProtocolVersion.MCPE_0_14 ? REV_014 : REV_015).get(wireId);
    }

    public static boolean isBatchPacket(PeProtocolVersion version, int wireId) {
        return wireId == wireId(version, LogicalPacket.BATCH);
    }
}
