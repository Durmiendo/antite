#include <stdint.h>
#include <stddef.h>

typedef struct {
    const uint8_t *data;
    size_t size;
} TabResult;

int tabs_call(const char *path, const uint8_t *request, size_t size, TabResult *result);
void tabs_free(TabResult *result);
