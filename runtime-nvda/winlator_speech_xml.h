#ifndef WINLATOR_SPEECH_XML_H
#define WINLATOR_SPEECH_XML_H
#include <wctype.h>

// Keep the existing local plain-text path for basic XML, long messages and
// mark callbacks. Never split an XML document between transport frames.
static inline BOOL ws_rich_xml(const wchar_t *text) {
    if(wcslen(text)>3000)return FALSE;
    for(const wchar_t *p=text;(p=wcschr(p,L'<'))!=NULL;p++) {
        const wchar_t *tags[]={L"prosody",L"say-as",L"sub",L"break ",L"silence",L"spell",L"rate ",L"pitch ",L"volume ",L"metadata",L"desc>"};
        for(size_t i=0;i<sizeof(tags)/sizeof(tags[0]);i++)
            if(!_wcsnicmp(p+1,tags[i],wcslen(tags[i])))return TRUE;
    }
    return FALSE;
}

static inline size_t shim_decode_xml_entity(const wchar_t *src, size_t len, size_t pos,
                                     wchar_t *out, size_t *out_count) {
    *out_count = 0;
    if (pos >= len || src[pos] != L'&') return 0;

    size_t semi = pos + 1;
    while (semi < len && semi - pos <= 16 && src[semi] != L';') {
        if (src[semi] == L'<' || src[semi] == L'&' || iswspace(src[semi])) {
            return 0;
        }
        semi++;
    }
    if (semi >= len || src[semi] != L';') return 0;

    size_t ent_len = semi - (pos + 1);
    const wchar_t *ent = src + pos + 1;

    if (ent_len == 3 && wcsncmp(ent, L"amp", 3) == 0) {
        out[0] = L'&';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 2 && wcsncmp(ent, L"lt", 2) == 0) {
        out[0] = L'<';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 2 && wcsncmp(ent, L"gt", 2) == 0) {
        out[0] = L'>';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 4 && wcsncmp(ent, L"quot", 4) == 0) {
        out[0] = L'"';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len == 4 && wcsncmp(ent, L"apos", 4) == 0) {
        out[0] = L'\'';
        *out_count = 1;
        return semi - pos + 1;
    }
    if (ent_len >= 2 && ent[0] == L'#') {
        unsigned long cp = 0;
        size_t k = 1;
        if (ent[1] == L'x' || ent[1] == L'X') {
            k = 2;
            if (k >= ent_len) return 0;
            for (; k < ent_len; k++) {
                wchar_t c = ent[k];
                if (c >= L'0' && c <= L'9') cp = cp * 16UL + (unsigned long)(c - L'0');
                else if (c >= L'a' && c <= L'f') cp = cp * 16UL + (unsigned long)(c - L'a' + 10);
                else if (c >= L'A' && c <= L'F') cp = cp * 16UL + (unsigned long)(c - L'A' + 10);
                else return 0;
                if (cp > 0x10FFFFUL) return 0;
            }
        } else {
            for (; k < ent_len; k++) {
                wchar_t c = ent[k];
                if (c >= L'0' && c <= L'9') cp = cp * 10UL + (unsigned long)(c - L'0');
                else return 0;
                if (cp > 0x10FFFFUL) return 0;
            }
        }
        if (cp == 0 || (cp >= 0xD800UL && cp <= 0xDFFFUL)) return 0;
        if (cp <= 0xFFFFUL) {
            out[0] = (wchar_t)cp;
            *out_count = 1;
        } else {
            cp -= 0x10000UL;
            out[0] = (wchar_t)(0xD800UL + (cp >> 10));
            out[1] = (wchar_t)(0xDC00UL + (cp & 0x3FFUL));
            *out_count = 2;
        }
        return semi - pos + 1;
    }

    return 0;
}

// Extract spoken text without expanding external entities. Preserve literal
// comparisons in game messages and keep adjacent paragraphs apart.
static inline wchar_t *ws_xml_text(const wchar_t *src) {
    size_t len=wcslen(src),j=0;
    wchar_t *out=malloc((len+1)*sizeof(*out));
    if(!out)return NULL;
    for(size_t i=0;i<len;) {
        if(src[i]==L'&') {
            size_t count=0;
            size_t consumed=shim_decode_xml_entity(src,len,i,out+j,&count);
            if(consumed) { i+=consumed; j+=count; continue; }
        }
        if(src[i]!=L'<') { out[j++]=src[i++]; continue; }
        if(!wcsncmp(src+i,L"<![CDATA[",9)) {
            i+=9;
            const wchar_t *end=wcsstr(src+i,L"]]>");
            size_t n=end?(size_t)(end-src-i):len-i;
            memcpy(out+j,src+i,n*sizeof(*out));
            i+=n+(end?3:0);
            j+=n;
            continue;
        }
        if(!wcsncmp(src+i,L"<!--",4)) {
            const wchar_t *end=wcsstr(src+i+4,L"-->");
            i=end?(size_t)(end-src)+3:len;
            continue;
        }
        size_t name=i+1+(src[i+1]==L'/');
        if(!iswalpha(src[name]) && src[name]!=L'!' && src[name]!=L'?') {
            out[j++]=src[i++];
            continue;
        }
        size_t k=name;
        while(k<len && !iswspace(src[k]) && src[k]!=L'/' && src[k]!=L'>')k++;
        size_t n=k-name;
        wchar_t quote=0;
        for(;k<len;k++) {
            if(quote) { if(src[k]==quote)quote=0; }
            else if(src[k]==L'\'' || src[k]==L'"')quote=src[k];
            else if(src[k]==L'>')break;
        }
        if(k==len) {
            memcpy(out+j,src+i,(len-i)*sizeof(*out));
            j+=len-i;
            break;
        }
        if(j && !iswspace(out[j-1]) &&
           ((n==1 && (towlower(src[name])==L'p' || towlower(src[name])==L's')) ||
            (n==5 && !_wcsnicmp(src+name,L"break",5)) ||
            (n==7 && !_wcsnicmp(src+name,L"silence",7)))) out[j++]=L' ';
        i=k+1;
    }
    out[j]=0;
    return out;
}
#endif
