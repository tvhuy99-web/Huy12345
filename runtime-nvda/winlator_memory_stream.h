#ifndef WINLATOR_MEMORY_STREAM_H
#define WINLATOR_MEMORY_STREAM_H

// ISpStream used by native game clients. IStream storage is provided by COM.
static const GUID game_memory_clsid={0x5fb7ef7d,0xdff4,0x468a,{0xb6,0xb7,0x2f,0xcb,0xd1,0x88,0xf9,0x94}};
static const GUID game_wave_id={0xc31adbae,0x527f,0x4ff5,{0xa2,0x30,0xf6,0x2b,0xb6,0x1f,0xf7,0x0c}};
typedef struct GameMemoryStream {
    ISpStream iface;
    volatile LONG refs;
    IStream *base;
    WAVEFORMATEX format;
} GameMemoryStream;

static HRESULT STDMETHODCALLTYPE gm_query(ISpStream *s,REFIID iid,void **out) {
    if(!out)return E_POINTER;
    *out=NULL;
    if(!IsEqualIID(iid,&IID_IUnknown) && !IsEqualIID(iid,&IID_ISequentialStream) &&
       !IsEqualIID(iid,&IID_IStream) && !IsEqualIID(iid,&IID_ISpStreamFormat) &&
       !IsEqualIID(iid,&IID_ISpStream))return E_NOINTERFACE;
    *out=s;
    s->lpVtbl->AddRef(s);
    return S_OK;
}
static ULONG STDMETHODCALLTYPE gm_add(ISpStream *s) {
    return InterlockedIncrement(&((GameMemoryStream *)s)->refs);
}
static ULONG STDMETHODCALLTYPE gm_release(ISpStream *s) {
    GameMemoryStream *m=(GameMemoryStream *)s;
    ULONG refs=InterlockedDecrement(&m->refs);
    if(!refs) {
        if(m->base)IStream_Release(m->base);
        free(m);
        dll_release();
    }
    return refs;
}
#define GM_BASE IStream *base=((GameMemoryStream *)s)->base; if(!base)return STG_E_REVERTED
static HRESULT STDMETHODCALLTYPE gm_read(ISpStream *s,void *buf,ULONG cb,ULONG *n) {
    GM_BASE;
    return IStream_Read(base,buf,cb,n);
}
static HRESULT STDMETHODCALLTYPE gm_write(ISpStream *s,const void *buf,ULONG cb,ULONG *n) {
    GM_BASE;
    return IStream_Write(base,buf,cb,n);
}
static HRESULT STDMETHODCALLTYPE gm_seek(ISpStream *s,LARGE_INTEGER move,DWORD origin,ULARGE_INTEGER *pos) {
    GM_BASE;
    return IStream_Seek(base,move,origin,pos);
}
static HRESULT STDMETHODCALLTYPE gm_size(ISpStream *s,ULARGE_INTEGER size) {
    GM_BASE;
    return IStream_SetSize(base,size);
}
static HRESULT STDMETHODCALLTYPE gm_copy(ISpStream *s,IStream *to,ULARGE_INTEGER size,ULARGE_INTEGER *read,ULARGE_INTEGER *written) {
    GM_BASE;
    return IStream_CopyTo(base,to,size,read,written);
}
static HRESULT STDMETHODCALLTYPE gm_commit(ISpStream *s,DWORD flags) {
    GM_BASE;
    return IStream_Commit(base,flags);
}
static HRESULT STDMETHODCALLTYPE gm_revert(ISpStream *s) {
    GM_BASE;
    return IStream_Revert(base);
}
static HRESULT STDMETHODCALLTYPE gm_lock(ISpStream *s,ULARGE_INTEGER at,ULARGE_INTEGER size,DWORD flags) {
    GM_BASE;
    return IStream_LockRegion(base,at,size,flags);
}
static HRESULT STDMETHODCALLTYPE gm_unlock(ISpStream *s,ULARGE_INTEGER at,ULARGE_INTEGER size,DWORD flags) {
    GM_BASE;
    return IStream_UnlockRegion(base,at,size,flags);
}
static HRESULT STDMETHODCALLTYPE gm_stat(ISpStream *s,STATSTG *stat,DWORD flags) {
    GM_BASE;
    return IStream_Stat(base,stat,flags);
}
static HRESULT STDMETHODCALLTYPE gm_clone(ISpStream *s,IStream **copy) {
    GM_BASE;
    return IStream_Clone(base,copy);
}
static HRESULT STDMETHODCALLTYPE gm_format(ISpStream *s,GUID *id,WAVEFORMATEX **fmt) {
    if(!fmt || !id)return E_POINTER;
    *fmt=CoTaskMemAlloc(sizeof(**fmt));
    if(!*fmt)return E_OUTOFMEMORY;
    *id=game_wave_id;
    **fmt=((GameMemoryStream *)s)->format;
    return S_OK;
}
static HRESULT STDMETHODCALLTYPE gm_set(ISpStream *s,IStream *source,REFGUID id,const WAVEFORMATEX *fmt) {
    if(!source || source==(IStream *)s || !id || !IsEqualGUID(id,&game_wave_id) || !fmt ||
       fmt->wFormatTag!=WAVE_FORMAT_PCM || fmt->cbSize!=0 || fmt->nChannels<1 || fmt->nChannels>2 ||
       (fmt->wBitsPerSample!=8 && fmt->wBitsPerSample!=16) || fmt->nSamplesPerSec<8000 ||
       fmt->nSamplesPerSec>192000 || fmt->nBlockAlign!=fmt->nChannels*fmt->wBitsPerSample/8)return E_INVALIDARG;
    GameMemoryStream *m=(GameMemoryStream *)s;
    IStream_AddRef(source);
    if(m->base)IStream_Release(m->base);
    m->base=source;
    m->format=*fmt;
    return S_OK;
}
static HRESULT STDMETHODCALLTYPE gm_get(ISpStream *s,IStream **out) {
    if(!out)return E_POINTER;
    *out=NULL;
    GM_BASE;
    IStream_AddRef(base);
    *out=base;
    return S_OK;
}
static HRESULT STDMETHODCALLTYPE gm_bind(ISpStream *s,LPCWSTR path,SPFILEMODE mode,const GUID *id,
                                         const WAVEFORMATEX *fmt,ULONGLONG events) {
    (void)s;(void)path;(void)mode;(void)id;(void)fmt;(void)events;
    return E_NOTIMPL;
}
static HRESULT STDMETHODCALLTYPE gm_close(ISpStream *s) {
    GameMemoryStream *m=(GameMemoryStream *)s;
    if(m->base)IStream_Release(m->base);
    m->base=NULL;
    return S_OK;
}
#undef GM_BASE
static ISpStreamVtbl gm_methods={
    gm_query,gm_add,gm_release,gm_read,gm_write,gm_seek,gm_size,gm_copy,gm_commit,gm_revert,
    gm_lock,gm_unlock,gm_stat,gm_clone,gm_format,gm_set,gm_get,gm_bind,gm_close
};
static HRESULT game_memory_create(REFIID iid,void **out) {
    if(!out)return E_POINTER;
    *out=NULL;
    GameMemoryStream *m=calloc(1,sizeof(*m));
    if(!m)return E_OUTOFMEMORY;
    HRESULT hr=CreateStreamOnHGlobal(NULL,TRUE,&m->base);
    if(FAILED(hr)) {free(m);return hr;}
    m->refs=1;
    m->iface.lpVtbl=&gm_methods;
    m->format=(WAVEFORMATEX){WAVE_FORMAT_PCM,1,24000,48000,2,16,0};
    dll_add_ref();
    hr=gm_query(&m->iface,iid,out);
    gm_release(&m->iface);
    return hr;
}
#endif
