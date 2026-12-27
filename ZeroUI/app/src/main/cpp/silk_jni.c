#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include "SKP_Silk_SDK_API.h"

static void le16(FILE *f,uint16_t v) { fputc(v&255,f); fputc(v>>8,f); }
static void le32(FILE *f,uint32_t v) { le16(f,v&65535); le16(f,v>>16); }
static void wav_header(FILE *f,uint32_t bytes) {
    rewind(f); fwrite("RIFF",1,4,f); le32(f,bytes+36); fwrite("WAVEfmt ",1,8,f);
    le32(f,16); le16(f,1); le16(f,1); le32(f,24000); le32(f,48000); le16(f,2); le16(f,16);
    fwrite("data",1,4,f); le32(f,bytes);
}

/* Bounded streaming decoder. Paths are local source/cache only, never shell arguments.
 * Native code writes to a unique pending file; Kotlin verifies/promotes or deletes it.
 */
JNIEXPORT jint JNICALL Java_com_zeroui_template_wechat_SilkDecoder_decodeNative(JNIEnv *env,jobject self,jstring source,jstring destination) {
    (void)self;
    const char *src=(*env)->GetStringUTFChars(env,source,0);
    const char *dst=(*env)->GetStringUTFChars(env,destination,0);
    FILE *in=NULL,*out=NULL; void *decoder=NULL; int result=-1,packets=0;
    uint32_t total=0;
    if(!src || !dst) goto done;
    in=fopen(src,"rb"); if(!in) goto done;
    int prefix=fgetc(in); if(prefix != 2) { if(prefix != '#') { result=-2; goto done; } ungetc(prefix,in); }
    char header[9]; if(fread(header,1,9,in) != 9 || memcmp(header,"#!SILK_V3",9)) { result=-2; goto done; }
    int stateSize=0;
    if(SKP_Silk_SDK_Get_Decoder_Size(&stateSize) || stateSize <= 0 || stateSize > 1024*1024) { result=-3; goto done; }
    decoder=calloc(1,stateSize); if(!decoder || SKP_Silk_SDK_InitDecoder(decoder)) { result=-3; goto done; }
    out=fopen(dst,"wb+"); if(!out) { result=-4; goto done; } wav_header(out,0); fseek(out,44,SEEK_SET);
    SKP_SILK_SDK_DecControlStruct control; memset(&control,0,sizeof(control)); control.API_sampleRate=24000; control.framesPerPacket=1;
    unsigned char packet[10240]; SKP_int16 pcm[960];
    while(1) {
        int low=fgetc(in); if(low==EOF) break;
        int high=fgetc(in); if(high==EOF) { result=-5; goto done; }
        int16_t size=(int16_t)((high<<8)|low);
        if(size == -1) break;
        if(size <= 0 || size > (int)sizeof(packet) || fread(packet,1,size,in) != (size_t)size) { result=-5; goto done; }
        if(++packets > 180000) { result=-6; goto done; }
        int frames=0;
        do {
            SKP_int16 samples=960;
            int code=SKP_Silk_SDK_Decode(decoder,&control,0,packet,size,pcm,&samples);
            if(code || samples <= 0 || samples > 960 || ++frames > 5) { result=-7; goto done; }
            if(total+(uint32_t)samples*2 > 180U*1024*1024) { result=-6; goto done; }
            for(int i=0;i<samples;i++) le16(out,(uint16_t)pcm[i]);
            total+=(uint32_t)samples*2;
            if(ferror(out)) { result=-8; goto done; }
        } while(control.moreInternalDecoderFrames);
    }
    if(!total || ferror(in)) { result=-9; goto done; }
    wav_header(out,total); if(fflush(out) || ferror(out)) { result=-8; goto done; }
    result=0;
done:
    if(in) fclose(in);
    if(out && fclose(out) && result==0) result=-8;
    free(decoder);
    if(src) (*env)->ReleaseStringUTFChars(env,source,src);
    if(dst) (*env)->ReleaseStringUTFChars(env,destination,dst);
    return result;
}
