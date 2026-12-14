#include <jni.h>
#include <android/log.h>
#include <stdio.h>

#define JSIGNATURE_STRING "Ljava/lang/String;"
#define JSIGNATURE_ARRAY_STRING "[Ljava/lang/String;"

static inline jvalue getJFieldByName(JNIEnv *env, jobject obj, const char *name, const char *signature) {
    jvalue result;
    result.i = 0;

    jclass objClass = (*env)->GetObjectClass(env, obj);
    jfieldID fieldId = (*env)->GetFieldID(env, objClass, name, signature);

    if (fieldId == 0) {
        (*env)->DeleteLocalRef(env, objClass);
        return result;
    }

    switch (*signature) {
        case '[':
        case 'L':
            result.l = (*env)->GetObjectField(env, obj, fieldId);
            break;
        case 'Z':
            result.z = (*env)->GetBooleanField(env, obj, fieldId);
            break;
        case 'B':
            result.b = (*env)->GetByteField(env, obj, fieldId);
            break;
        case 'C':
            result.c = (*env)->GetCharField(env, obj, fieldId);
            break;
        case 'S':
            result.s = (*env)->GetShortField(env, obj, fieldId);
            break;
        case 'I':
            result.i = (*env)->GetIntField(env, obj, fieldId);
            break;
        case 'J':
            result.j = (*env)->GetLongField(env, obj, fieldId);
            break;
        case 'F':
            result.f = (*env)->GetFloatField(env, obj, fieldId);
            break;
        case 'D':
            result.d = (*env)->GetDoubleField(env, obj, fieldId);
            break;
        default:
            (*env)->FatalError(env, "Illegal signature");
    }

    (*env)->DeleteLocalRef(env, objClass);
    return result;
}