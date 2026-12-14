package com.mcpebridge.protocol.java;

/**
 * Minecraft Java Edition 1.8.8 (Protocol 47) packet IDs.
 */
public final class JavaPacketIds {

    private JavaPacketIds() {
    }

    public static final int PROTOCOL_VERSION = 47;

    // Login State
    public static final int LOGIN_CB_DISCONNECT = 0x00;
    public static final int LOGIN_CB_SUCCESS = 0x02;
    public static final int LOGIN_CB_SET_COMPRESSION = 0x03;

    public static final int LOGIN_SB_START = 0x00;

    // Play State - Clientbound (Server -> Java Client)
    public static final int PLAY_CB_KEEP_ALIVE = 0x00;
    public static final int PLAY_CB_JOIN_GAME = 0x01;
    public static final int PLAY_CB_CHAT_MESSAGE = 0x02;
    public static final int PLAY_CB_TIME_UPDATE = 0x03;
    public static final int PLAY_CB_SPAWN_POSITION = 0x05;
    public static final int PLAY_CB_UPDATE_HEALTH = 0x06;
    public static final int PLAY_CB_RESPAWN = 0x07;
    public static final int PLAY_CB_PLAYER_POS_LOOK = 0x08;
    public static final int PLAY_CB_HELD_ITEM_CHANGE = 0x09;
    public static final int PLAY_CB_ANIMATION = 0x0B;
    public static final int PLAY_CB_SPAWN_PLAYER = 0x0C;
    public static final int PLAY_CB_COLLECT_ITEM = 0x0D;
    public static final int PLAY_CB_SPAWN_OBJECT = 0x0E;
    public static final int PLAY_CB_SPAWN_MOB = 0x0F;
    public static final int PLAY_CB_ENTITY_EQUIPMENT = 0x04;
    public static final int PLAY_CB_SPAWN_EXPERIENCE_ORB = 0x11;
    public static final int PLAY_CB_ENTITY_VELOCITY = 0x12;
    public static final int PLAY_CB_DESTROY_ENTITIES = 0x13;
    public static final int PLAY_CB_ENTITY_TELEPORT = 0x18;
    public static final int PLAY_CB_ENTITY_HEAD_LOOK = 0x19;
    public static final int PLAY_CB_ENTITY_STATUS = 0x1A;
    public static final int PLAY_CB_ENTITY_METADATA = 0x1C;
    public static final int PLAY_CB_ENTITY_EFFECT = 0x1D;
    public static final int PLAY_CB_REMOVE_ENTITY_EFFECT = 0x1E;
    public static final int PLAY_CB_SET_EXPERIENCE = 0x1F;
    public static final int PLAY_CB_ENTITY_PROPERTIES = 0x20;
    public static final int PLAY_CB_CHUNK_DATA = 0x21;
    public static final int PLAY_CB_BLOCK_CHANGE = 0x23;
    public static final int PLAY_CB_CHANGE_GAME_STATE = 0x2B;
    public static final int PLAY_CB_SPAWN_GLOBAL_ENTITY = 0x2C;
    public static final int PLAY_CB_OPEN_WINDOW = 0x2D;
    public static final int PLAY_CB_CLOSE_WINDOW = 0x2E;
    public static final int PLAY_CB_SET_SLOT = 0x2F;
    public static final int PLAY_CB_WINDOW_ITEMS = 0x30;
    public static final int PLAY_CB_WINDOW_PROPERTY = 0x31;
    public static final int PLAY_CB_CONFIRM_TRANSACTION = 0x32;
    public static final int PLAY_CB_UPDATE_SIGN = 0x33;
    public static final int PLAY_CB_MAP = 0x34;
    public static final int PLAY_CB_PLAYER_LIST_ITEM = 0x38;
    public static final int PLAY_CB_PLAYER_ABILITIES = 0x39;
    public static final int PLAY_CB_TEAMS = 0x3E;
    public static final int PLAY_CB_DISCONNECT = 0x40;
    public static final int PLAY_CB_TITLE = 0x45;

    // Play State - Serverbound (Java Client -> Server)
    public static final int PLAY_SB_KEEP_ALIVE = 0x00;
    public static final int PLAY_SB_CHAT_MESSAGE = 0x01;
    public static final int PLAY_SB_USE_ENTITY = 0x02;
    public static final int PLAY_SB_PLAYER = 0x03;
    public static final int PLAY_SB_PLAYER_POSITION = 0x04;
    public static final int PLAY_SB_PLAYER_LOOK = 0x05;
    public static final int PLAY_SB_PLAYER_POS_LOOK = 0x06;
    public static final int PLAY_SB_PLAYER_DIGGING = 0x07;
    public static final int PLAY_SB_PLAYER_BLOCK_PLACEMENT = 0x08;
    public static final int PLAY_SB_HELD_ITEM_CHANGE = 0x09;
    public static final int PLAY_SB_ANIMATION = 0x0A;
    public static final int PLAY_SB_ENTITY_ACTION = 0x0B;
    public static final int PLAY_SB_CLOSE_WINDOW = 0x0D;
    public static final int PLAY_SB_CLICK_WINDOW = 0x0E;
    public static final int PLAY_SB_CONFIRM_TRANSACTION = 0x0F;
    public static final int PLAY_SB_CREATIVE_INVENTORY_ACTION = 0x10;
    public static final int PLAY_SB_CLIENT_SETTINGS = 0x15;
    public static final int PLAY_SB_CLIENT_STATUS = 0x16;
}
