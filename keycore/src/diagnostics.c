#include "keycore.h"
#include <sys/mman.h>
#include <unistd.h>

JNIEXPORT jint JNICALL Java_dev_antite_keys_KeyCore_probeMemory(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    long size = sysconf(_SC_PAGESIZE);
    if (size <= 0) return -1;
    unsigned char *page = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (page == MAP_FAILED) return -1;
    int mask = 0;
    if (mlock(page, size) == 0) mask |= 1;
    if (madvise(page, size, MADV_DONTDUMP) == 0) mask |= 2;
    memset(page, 0x5a, size);
    sodium_memzero(page, size);
    if (sodium_is_zero(page, size)) mask |= 4;
    if (mprotect(page, size, PROT_NONE) == 0 &&
        mprotect(page, size, PROT_READ) == 0 &&
        mprotect(page, size, PROT_READ | PROT_WRITE) == 0) mask |= 8;
    if (munmap(page, size) != 0) return -1;
    return mask;
}
