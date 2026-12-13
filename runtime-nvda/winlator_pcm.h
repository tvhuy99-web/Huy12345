#ifndef WINLATOR_PCM_H
#define WINLATOR_PCM_H
#include "winlator_speech_common.h"

// The synthesizer may take several seconds. A purge or shutdown should
// also interrupt a render that has not delivered its first sample yet.
static inline BOOL ws_pcm_read(SOCKET sock,char *dst,int length,HANDLE cancel,ULONGLONG deadline) {
    if(!cancel)return ws_recv_all(sock,dst,length);
    while(length>0) {
        if(WaitForSingleObject(cancel,0)==WAIT_OBJECT_0 || GetTickCount64()>=deadline)return FALSE;
        fd_set readable;
        FD_ZERO(&readable);
        FD_SET(sock,&readable);
        struct timeval interval={0,50000};
        int ready=select((int)sock+1,&readable,NULL,NULL,&interval);
        if(ready<0)return FALSE;
        if(!ready)continue;
        int n=recv(sock,dst,length,0);
        if(n<=0)return FALSE;
        length-=n;
        dst+=n;
    }
    return TRUE;
}

static inline void *ws_render_pcm(HANDLE cancel,int rate,int pitch,int volume,int symbols,BOOL spell,BOOL descriptions,const char *voice,const char *text, uint64_t *buffer_size, int *channels, int *sample_rate, int *bits_per_sample) {
    if (buffer_size) *buffer_size = 0;
    if (channels) *channels = 0;
    if (sample_rate) *sample_rate = 0;
    if (bits_per_sample) *bits_per_sample = 0;
    if (!text || !*text || !buffer_size) return NULL;
    size_t len=strlen(text);
    if (len>WS_MAX_TEXT_UTF8) return NULL;
    int port=0;
    char token[65]={0};
    if (!ws_read_voice_config(&port,token)) return NULL;
    if (g_ws_lock_ready) EnterCriticalSection(&g_ws_lock);
    ws_ensure_wsa();
    BOOL ready=g_ws_wsa_ready;
    if (g_ws_lock_ready) LeaveCriticalSection(&g_ws_lock);
    if (!ready) return NULL;

    // Independent connection so a synchronous render never stalls stop or live speech.
    SOCKET sock=ws_open_authenticated(port,token);
    if (sock==INVALID_SOCKET) return NULL;
    DWORD timeout=15000;
    setsockopt(sock,SOL_SOCKET,SO_RCVTIMEO,(const char *)&timeout,sizeof(timeout));
    int cap=(int)len*6+1800;
    char *frame=(char *)malloc((size_t)cap);
    char *pcm=NULL;
    if (!frame) goto done;
    int prefix=snprintf(frame,(size_t)cap,
        "{\"type\":\"direct_pcm\",\"rate\":%d,\"pitch\":%d,\"symbols\":%d,"
        "\"spell\":%s,\"descriptions\":%s,",
        rate,pitch,symbols,
        spell?"true":"false",descriptions?"true":"false");
    if(prefix<=0 || prefix+4>=cap)goto done;
    int voice_len=ws_voice_json(frame+prefix,cap-prefix,voice);
    if(voice_len<0)goto done;
    prefix+=voice_len;
    memcpy(frame+prefix,"\"text\":\"",8);
    prefix+=8;
    int escaped=ws_json_escape(text,(int)len,frame+prefix,cap-prefix-4);
    memcpy(frame+prefix+escaped,"\"}",3);
    if (!ws_send_frame(sock,frame,prefix+escaped+2)) goto done;
    uint32_t header[4];
    ULONGLONG deadline=GetTickCount64()+15000;
    if(!ws_pcm_read(sock,(char *)header,sizeof(header),cancel,deadline))goto done;
    uint32_t size=ntohl(header[0]),hz=ntohl(header[1]),ch=ntohl(header[2]),bits=ntohl(header[3]);
    if (!size || size>8388608 || hz<8000 || hz>192000 || ch<1 || ch>2 ||
        (bits!=8 && bits!=16) || size%(ch*(bits/8))) goto done;
    pcm=(char *)malloc(size);
    if (!pcm || !ws_pcm_read(sock,pcm,(int)size,cancel,deadline)) {
        free(pcm);
        pcm=NULL;
        goto done;
    }
    // PCM is returned to the game mixer. Apply only an explicit game gain.
    if(volume>=0 && volume<100) {
        if(bits==16) {
            int16_t *samples=(int16_t *)pcm;
            for(uint32_t i=0;i<size/2;i++)samples[i]=(int16_t)(samples[i]*volume/100);
        } else {
            unsigned char *samples=(unsigned char *)pcm;
            for(uint32_t i=0;i<size;i++)samples[i]=(unsigned char)(128+(samples[i]-128)*volume/100);
        }
    }
    *buffer_size=size;
    if (channels) *channels=(int)ch;
    if (sample_rate) *sample_rate=(int)hz;
    if (bits_per_sample) *bits_per_sample=(int)bits;
done:
    free(frame);
    closesocket(sock);
    return pcm;
}

// Convert whole interleaved PCM frames with linear interpolation and a
// bounded output buffer. 8-bit PCM is unsigned, 16-bit PCM is signed.
static inline int ws_sample(const unsigned char *p,int bits,int channels,int out_channels,int c) {
    int a=bits==8?((int)p[0]-128)*256:((const int16_t *)p)[0];
    if(channels==1)return a;
    int b=bits==8?((int)p[1]-128)*256:((const int16_t *)p)[1];
    return out_channels==1?(a+b)/2:(c?b:a);
}
static inline unsigned char *ws_convert_pcm(const unsigned char *input,uint64_t size,int hz,int channels,int bits,
                                            int out_hz,int out_channels,int out_bits,ULONG *length) {
    *length=0;
    if(!input || !size || size>8388608 || hz<8000 || hz>192000 || out_hz<8000 || out_hz>192000 ||
       (channels!=1 && channels!=2) || (out_channels!=1 && out_channels!=2) ||
       (bits!=8 && bits!=16) || (out_bits!=8 && out_bits!=16))return NULL;
    int stride=channels*(bits/8);
    if(size%stride)return NULL;
    uint64_t frames=size/stride;
    uint64_t count=(frames*out_hz+hz/2)/hz;
    uint64_t bytes=count*out_channels*(out_bits/8);
    if(!bytes || bytes>33554432)return NULL;
    unsigned char *out=malloc((size_t)bytes);
    if(!out)return NULL;
    for(uint64_t i=0;i<count;i++) {
        uint64_t pos=i*hz,frame=pos/out_hz;
        int frac=(int)(pos%out_hz);
        const unsigned char *left=input+frame*stride;
        const unsigned char *right=frame+1<frames?left+stride:left;
        for(int c=0;c<out_channels;c++) {
            int a=ws_sample(left,bits,channels,out_channels,c);
            int b=ws_sample(right,bits,channels,out_channels,c);
            int sample=a+(int)(((int64_t)b-a)*frac/out_hz);
            if(out_bits==16)((int16_t *)out)[i*out_channels+c]=(int16_t)sample;
            else out[i*out_channels+c]=(unsigned char)((sample+32768)/256);
        }
    }
    *length=(ULONG)bytes;
    return out;
}
#endif
