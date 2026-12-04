/* JNI-обгортка LZMA2-розпакувальника з LZMA SDK (public domain) для dev.gameinstaller.inno.NativeLzma2 */
#include <jni.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include "Lzma2Dec.h"

static void *gi_alloc(ISzAllocPtr p, size_t size) { (void)p; return malloc(size); }
static void gi_free(ISzAllocPtr p, void *a) { (void)p; free(a); }
static const ISzAlloc g_alloc = { gi_alloc, gi_free };

JNIEXPORT jlong JNICALL Java_dev_gameinstaller_inno_NativeLzma2_init(JNIEnv *env, jclass c, jint prop)
{
  (void)env; (void)c;
  CLzma2Dec *p = (CLzma2Dec *) calloc(1, sizeof(CLzma2Dec));
  if (!p) return 0;
  Lzma2Dec_Construct(p);
  if (Lzma2Dec_Allocate(p, (Byte) prop, &g_alloc) != SZ_OK) { free(p); return 0; }
  Lzma2Dec_Init(p);
  return (jlong)(intptr_t) p;
}

JNIEXPORT void JNICALL Java_dev_gameinstaller_inno_NativeLzma2_free(JNIEnv *env, jclass c, jlong h)
{
  (void)env; (void)c;
  CLzma2Dec *p = (CLzma2Dec *)(intptr_t) h;
  if (!p) return;
  Lzma2Dec_Free(p, &g_alloc);
  free(p);
}

/* res[0] = спожито вхідних, res[1] = записано вихідних, res[2] = статус; повертає код SRes */
JNIEXPORT jint JNICALL Java_dev_gameinstaller_inno_NativeLzma2_decode(JNIEnv *env, jclass c, jlong h,
    jbyteArray in, jint inOff, jint inLen, jbyteArray out, jint outOff, jint outLen, jlongArray res)
{
  (void)c;
  CLzma2Dec *p = (CLzma2Dec *)(intptr_t) h;
  SizeT sl = (SizeT) inLen, dl = (SizeT) outLen;
  ELzmaStatus st = LZMA_STATUS_NOT_SPECIFIED;
  jbyte *src = (*env)->GetPrimitiveArrayCritical(env, in, NULL);
  jbyte *dst = (*env)->GetPrimitiveArrayCritical(env, out, NULL);
  if (!src || !dst) {
    if (dst) (*env)->ReleasePrimitiveArrayCritical(env, out, dst, JNI_ABORT);
    if (src) (*env)->ReleasePrimitiveArrayCritical(env, in, src, JNI_ABORT);
    return SZ_ERROR_MEM;
  }
  SRes r = Lzma2Dec_DecodeToBuf(p, (Byte *)dst + outOff, &dl, (const Byte *)src + inOff, &sl, LZMA_FINISH_ANY, &st);
  (*env)->ReleasePrimitiveArrayCritical(env, out, dst, 0);
  (*env)->ReleasePrimitiveArrayCritical(env, in, src, JNI_ABORT);
  jlong v[3] = { (jlong) sl, (jlong) dl, (jlong) st };
  (*env)->SetLongArrayRegion(env, res, 0, 3, v);
  return (jint) r;
}
