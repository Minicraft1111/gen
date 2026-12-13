package com.mcpebridge.network.raknet;

/**
 * RakNet Protocol 6 constants used by MCPE 0.14.3 (PocketMine / RakLib).
 */
public final class RakNetConstants {

    private RakNetConstants() {
    }

    public static final int RAKNET_PROTOCOL_VERSION = 6;
    public static final int DEFAULT_MTU_SIZE = 1447;
    public static final int MIN_MTU_SIZE = 400;

    public static final byte[] OFFLINE_MESSAGE_MAGIC = new byte[]{
            0x00, (byte) 0xff, (byte) 0xff, 0x00,
            (byte) 0xfe, (byte) 0xfe, (byte) 0xfe, (byte) 0xfe,
            (byte) 0xfd, (byte) 0xfd, (byte) 0xfd, (byte) 0xfd,
            0x12, 0x34, 0x56, 0x78
    };

    // Unconnected / Handshake RakNet Packet IDs
    public static final int ID_CONNECTED_PING = 0x00;
    public static final int ID_UNCONNECTED_PING = 0x01;
    public static final int ID_CONNECTED_PONG = 0x03;
    public static final int ID_OPEN_CONNECTION_REQUEST_1 = 0x05;
    public static final int ID_OPEN_CONNECTION_REPLY_1 = 0x06;
    public static final int ID_OPEN_CONNECTION_REQUEST_2 = 0x07;
    public static final int ID_OPEN_CONNECTION_REPLY_2 = 0x08;
    public static final int ID_CONNECTION_REQUEST = 0x09;
    public static final int ID_CONNECTION_REQUEST_ACCEPTED = 0x10;
    public static final int ID_NEW_INCOMING_CONNECTION = 0x13;
    public static final int ID_DISCONNECTION_NOTIFICATION = 0x15;
    public static final int ID_INCOMPATIBLE_PROTOCOL_VERSION = 0x1A;
    public static final int ID_UNCONNECTED_PONG = 0x1C;

    // Frame Set Range (DATA_PACKET_0 .. DATA_PACKET_F)
    public static final int DATA_PACKET_MIN = 0x80;
    public static final int DATA_PACKET_MAX = 0x8F;
    public static final int DATA_PACKET_4 = 0x84;

    // Reliability Control
    public static final int ID_NACK = 0xA0;
    public static final int ID_ACK = 0xC0;

    // Reliability Types
    public static final int RELIABILITY_UNRELIABLE = 0;
    public static final int RELIABILITY_UNRELIABLE_SEQUENCED = 1;
    public static final int RELIABILITY_RELIABLE = 2;
    public static final int RELIABILITY_RELIABLE_ORDERED = 3;
    public static final int RELIABILITY_RELIABLE_SEQUENCED = 4;

    // MCPE 0.14.3 p70 Encapsulated Wrapper Byte
    public static final int PE_014_WRAPPER_BYTE = 0x8E;
    public static final int PE_015_WRAPPER_BYTE = 0xFE;
}
