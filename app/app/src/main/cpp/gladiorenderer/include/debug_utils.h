#ifndef GLADIO_DEBUG_UTILS_H
#define GLADIO_DEBUG_UTILS_H

#include "gladio.h"
#include "gl_renderer.h"

static inline void printShaderLines(GLenum type, GLuint shaderId, GLuint programId, char* shaderSource, int len) {
    println("================ SHADER INFO: %s:%u GL_PROGRAM:%u ================", glEnumToString(type), shaderId, programId);
    int lineNo = 1;
    FOREACH_LINE(shaderSource, len + 1, println("%d: %s", lineNo++, line););
}

static inline void printASMSource(uint32_t id, char* asmSource) {
    println("================ ASM SOURCE: %d ================", id);
    int lineNo = 1;
    FOREACH_LINE(asmSource, strlen(asmSource) + 1, println("%d: %s", lineNo++, line););
}

#endif