#ifndef WINLATOR_SAPI_OUTPUT_H
#define WINLATOR_SAPI_OUTPUT_H
#include "winlator_pcm.h"

// Register IStream, whose standard COM proxy can be used on the speech worker.
// Never dereference the caller's apartment-bound stream from that worker.
typedef struct SapiOutput {
    volatile LONG refs;
    IGlobalInterfaceTable *table;
    DWORD cookie;
    WAVEFORMATEX format;
} SapiOutput;

static void output_release(SapiOutput *out) {
    if(!out || InterlockedDecrement(&out->refs))return;
    if(out->table) {
        if(out->cookie)out->table->lpVtbl->RevokeInterfaceFromGlobal(out->table,out->cookie);
        out->table->lpVtbl->Release(out->table);
    }
    free(out);
}

static HRESULT output_create(IUnknown *source,SapiOutput **result) {
    *result=NULL;
    if(!source)return S_OK;
    ISpStreamFormat *stream=NULL;
    HRESULT hr=source->lpVtbl->QueryInterface(source,&IID_ISpStreamFormat,(void **)&stream);
    if(FAILED(hr))return hr;
    GUID format_id={0};
    WAVEFORMATEX *fmt=NULL;
    hr=stream->lpVtbl->GetFormat(stream,&format_id,&fmt);
    if(SUCCEEDED(hr) && (!fmt || fmt->wFormatTag!=WAVE_FORMAT_PCM ||
       (fmt->nChannels!=1 && fmt->nChannels!=2) || (fmt->wBitsPerSample!=8 && fmt->wBitsPerSample!=16) ||
       fmt->nSamplesPerSec<8000 || fmt->nSamplesPerSec>192000 ||
       fmt->nBlockAlign!=fmt->nChannels*fmt->wBitsPerSample/8))hr=E_INVALIDARG;
    SapiOutput *out=NULL;
    if(SUCCEEDED(hr)) {
        out=calloc(1,sizeof(*out));
        if(!out)hr=E_OUTOFMEMORY;
    }
    if(SUCCEEDED(hr)) {
        out->refs=1;
        out->format=*fmt;
        hr=CoCreateInstance(&CLSID_StdGlobalInterfaceTable,NULL,CLSCTX_INPROC_SERVER,
                            &IID_IGlobalInterfaceTable,(void **)&out->table);
    }
    IStream *writer=NULL;
    if(SUCCEEDED(hr))hr=stream->lpVtbl->QueryInterface(stream,&IID_IStream,(void **)&writer);
    if(SUCCEEDED(hr))hr=out->table->lpVtbl->RegisterInterfaceInGlobal(out->table,(IUnknown *)writer,
                                                                      &IID_IStream,&out->cookie);
    if(writer)writer->lpVtbl->Release(writer);
    stream->lpVtbl->Release(stream);
    CoTaskMemFree(fmt);
    if(FAILED(hr))output_release(out);
    else *result=out;
    return hr;
}

static HRESULT output_query(SapiOutput *out,REFIID iid,void **result) {
    *result=NULL;
    if(!out)return S_FALSE;
    return out->table->lpVtbl->GetInterfaceFromGlobal(out->table,out->cookie,iid,result);
}

static WsState output_pcm(SapiOutput *out,const wchar_t *text,int count,int rate,int pitch,int volume,
                          const char *voice,HANDLE purge) {
    int bytes=WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,text,count,NULL,0,NULL,NULL);
    if(bytes<=0 || bytes>WS_MAX_TEXT_UTF8)return WS_ERROR;
    char *utf8=malloc((size_t)bytes+1);
    if(!utf8)return WS_ERROR;
    if(WideCharToMultiByte(CP_UTF8,WC_ERR_INVALID_CHARS,text,count,utf8,bytes,NULL,NULL)!=bytes) {
        free(utf8);
        return WS_ERROR;
    }
    utf8[bytes]=0;
    int channels,hz,bits;
    uint64_t size;
    unsigned char *raw=ws_render_pcm(purge,rate,pitch,volume,-1,FALSE,FALSE,voice,utf8,&size,&channels,&hz,&bits);
    free(utf8);
    if(!raw)return WaitForSingleObject(purge,0)==WAIT_OBJECT_0?WS_CANCELLED:WS_ERROR;
    ULONG length=0;
    unsigned char *converted=ws_convert_pcm(raw,size,hz,channels,bits,(int)out->format.nSamplesPerSec,
                                            out->format.nChannels,out->format.wBitsPerSample,&length);
    free(raw);
    if(!converted)return WS_ERROR;
    IStream *stream=NULL;
    HRESULT hr=output_query(out,&IID_IStream,(void **)&stream);
    WsState state=WS_ERROR;
    if(hr==S_OK && stream) {
        ULONG at=0;
        while(at<length) {
            if(WaitForSingleObject(purge,0)==WAIT_OBJECT_0) {state=WS_CANCELLED;break;}
            ULONG n=length-at>65536?65536:length-at,written=0;
            hr=stream->lpVtbl->Write(stream,converted+at,n,&written);
            if(FAILED(hr) || !written || written>n)break;
            at+=written;
        }
        if(at==length)state=WS_DONE;
        stream->lpVtbl->Release(stream);
    }
    free(converted);
    return state;
}
#endif
