package com.winlator.alsaserver;

import com.winlator.sysvshm.SysVSharedMemory;
import com.winlator.xconnector.ConnectedClient;
import com.winlator.xconnector.RequestHandler;
import com.winlator.xconnector.XConnectorEpoll;
import com.winlator.xconnector.XInputStream;
import com.winlator.xconnector.XOutputStream;
import com.winlator.xconnector.XStreamLock;

import java.io.IOException;
import java.nio.ByteBuffer;

public class ALSARequestHandler implements RequestHandler {
    private int maxSHMemoryId = 0;
    private static final ALSAClient.DataType[] FORMATS=ALSAClient.DataType.values();

    static boolean payloadReady(byte code,int length,int available,int sharedBytes) throws IOException {
        // A shared WRITE carries just a header on the socket. Its length describes PCM in shared memory.
        if(code==RequestCodes.WRITE) {
            if(length<0||length>ALSAClient.MAX_BUFFER_BYTES||(sharedBytes>=0&&length>sharedBytes))
                throw new IOException("Invalid ALSA write length");
            return sharedBytes>=0||available>=length;
        }
        int expected;
        switch(code) {
            case RequestCodes.MIN_BUFFER_SIZE:expected=6;break;
            case RequestCodes.PREPARE:expected=10;break;
            case RequestCodes.START:case RequestCodes.STOP:case RequestCodes.PAUSE:
            case RequestCodes.CLOSE:case RequestCodes.POINTER:case RequestCodes.DRAIN:expected=0;break;
            default:throw new IOException("Unknown ALSA request");
        }
        if(length!=expected)throw new IOException("Invalid ALSA request length");
        return available>=expected;
    }

    private static ALSAClient.DataType format(byte ordinal) throws IOException {
        if(ordinal<0||ordinal>=FORMATS.length)throw new IOException("Invalid PCM format");
        return FORMATS[ordinal];
    }

    @Override
    public boolean handleRequest(ConnectedClient client) throws IOException {
        ALSAClient alsaClient = (ALSAClient)client.getTag();
        XInputStream inputStream = client.getInputStream();
        XOutputStream outputStream = client.getOutputStream();

        if (inputStream.available() < 5) return false;
        byte requestCode = inputStream.readByte();
        int requestLength = inputStream.readInt();
        ByteBuffer sharedBuffer = alsaClient.getSharedBuffer();
        int sharedBytes=sharedBuffer==null?-1:sharedBuffer.capacity()-ALSAClient.BUFFER_OFFSET;
        if(!payloadReady(requestCode,requestLength,inputStream.available(),sharedBytes))return false;

        switch (requestCode) {
            case RequestCodes.CLOSE:
                alsaClient.release();
                break;
            case RequestCodes.START:
                alsaClient.start();
                break;
            case RequestCodes.STOP:
                alsaClient.stop();
                break;
            case RequestCodes.PAUSE:
                alsaClient.pause();
                break;
            case RequestCodes.PREPARE:
                alsaClient.setChannels(inputStream.readByte());
                alsaClient.setDataType(format(inputStream.readByte()));
                alsaClient.setSampleRate(inputStream.readInt());
                alsaClient.setBufferSize(inputStream.readInt());
                if(!alsaClient.isValidBufferSize())throw new IOException("Invalid ALSA buffer parameters");
                alsaClient.prepare();

                if (ALSAClient.USE_SHARED_MEMORY) createSharedMemory(alsaClient, outputStream);
                break;
            case RequestCodes.WRITE:
                if (sharedBuffer != null) {
                    copySharedBuffer(alsaClient, requestLength, outputStream);
                    alsaClient.writeDataToTrack(alsaClient.getAuxBuffer());
                    sharedBuffer.putInt(0, alsaClient.pointer());
                }
                else {
                    alsaClient.writeDataToTrack(inputStream.readByteBuffer(requestLength));
                }
                break;
            case RequestCodes.DRAIN:
                alsaClient.drain();
                break;
            case RequestCodes.POINTER:
                try (XStreamLock lock = outputStream.lock()) {
                    outputStream.writeInt(alsaClient.pointer());
                }
                break;
            case RequestCodes.MIN_BUFFER_SIZE:
                byte channels = inputStream.readByte();
                ALSAClient.DataType dataType = format(inputStream.readByte());
                int sampleRate = inputStream.readInt();
                int minBufferSize = ALSAClient.latencyMillisToBufferSize(alsaClient.options.latencyMillis, channels, dataType, sampleRate);

                try (XStreamLock lock = outputStream.lock()) {
                    outputStream.writeInt(minBufferSize);
                }
                break;
        }
        return true;
    }

    private void copySharedBuffer(ALSAClient alsaClient, int requestLength, XOutputStream outputStream) throws IOException {
        ByteBuffer sharedBuffer = alsaClient.getSharedBuffer();
        ByteBuffer auxBuffer = alsaClient.getAuxBuffer();

        auxBuffer.position(0).limit(requestLength);
        sharedBuffer.position(ALSAClient.BUFFER_OFFSET).limit(ALSAClient.BUFFER_OFFSET + requestLength);
        auxBuffer.put(sharedBuffer);

        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte((byte)1);
        }
    }

    private void createSharedMemory(ALSAClient alsaClient, XOutputStream outputStream) throws IOException {
        int shmSize = alsaClient.getBufferSizeInBytes() + ALSAClient.BUFFER_OFFSET;
        int fd = SysVSharedMemory.createMemoryFd("alsa-shm"+(++maxSHMemoryId), shmSize);

        if (fd >= 0) {
            ByteBuffer buffer = SysVSharedMemory.mapSHMSegment(fd, shmSize, 0, false);
            if (buffer != null) alsaClient.setSharedBuffer(buffer);
        }

        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte((byte)0);
            outputStream.setAncillaryFd(fd);
        }
        finally {
            if (fd >= 0) XConnectorEpoll.closeFd(fd);
        }
    }
}
