// Host: cc -std=c11 -O2 -Wall -Wextra -Werror camera_i420_test.c -o camera_i420_test
#define NG_CAMERA_UNIT_TEST
#include "../camera_i420.c"
#include <assert.h>
#include <limits.h>
#include <stdio.h>

// 两行亮度间有填充，最后一行无填充。两个色度平面共用 NV21 内存。
static const uint8_t luma[] = {1,2,3,4,99,99,5,6,7,8};
static const uint8_t vu[] = {11,9,12,10};
static const struct plane y = {luma, sizeof luma, 6, 1};
static const struct plane u = {vu + 1, sizeof vu - 1, 6, 2};
static const struct plane v = {vu, sizeof vu, 6, 2};

static void rotation_test(void) {
    const uint8_t expected[][12] = {
        {1,2,3,4,5,6,7,8, 9,10, 11,12},
        {5,1,6,2,7,3,8,4, 9,10, 11,12},
        {8,7,6,5,4,3,2,1, 10,9, 12,11},
        {4,8,3,7,2,6,1,5, 10,9, 12,11},
    };
    uint8_t out[14];
    for (int i = 0; i < 4; ++i) {
        int w = i % 2 ? 2 : 4, h = 8 / w;
        memset(out, 77, sizeof out);
        assert(pack_i420(y, u, v, 4, 2, i * 90, out + 1, 13, w, h));
        assert(out[0] == 77 && out[13] == 77);
        assert(memcmp(out + 1, expected[i], 12) == 0);
    }
    // NV12 与 NV21 都以调用方的 U/V 顺序为准，不能按地址大小猜测。
    assert(pack_i420(y, v, u, 4, 2, 0, out, 12, 4, 2));
    assert(!memcmp(out, expected[0], 8) && !memcmp(out + 8, "\013\014\011\012", 4));
    const uint8_t spaced[] = {1,0,2,0,3,0,4,0, 5,0,6,0,7,0,8};
    struct plane py = {spaced, sizeof spaced, 8, 2};
    struct plane pu = {expected[0] + 8, 2, 2, 1}, pv = {expected[0] + 10, 2, 2, 1};
    assert(pack_i420(py, pu, pv, 4, 2, 0, out, 12, 4, 2));
    assert(!memcmp(out, expected[0], 12));
}

static void scaling_test(void) {
    uint8_t out[96];
    // 4×2 放大至 8×4 后上下各留两行，旋转后左右各留两列。
    for (int rotate = 0; rotate <= 1; ++rotate) {
        assert(pack_i420(y, u, v, 4, 2, rotate * 90, out, sizeof out, 8, 8));
        for (int j = 0; j < 8; ++j) for (int i = 0; i < 8; ++i) {
            int x = rotate ? j : i, z = rotate ? 7 - i : j;
            int border = z < 2 || z >= 6;
            assert(out[8*j + i] == (border ? 16 : 1 + x/2 + (z/2 - 1)*4));
            assert(out[64 + 4*(j/2) + i/2] == (border ? 128 : 9 + x/4));
            assert(out[80 + 4*(j/2) + i/2] == (border ? 128 : 11 + x/4));
        }
    }
    // 非整数缩小 6×4 -> 4×2，核对中心取样和两个独立的色度步幅。
    uint8_t data[24], red[] = {7,8,9,0,0,10,11,12};
    for (int i = 0; i < 24; ++i) data[i] = (uint8_t)i;
    struct plane py = {data, 24, 6, 1}, pu = {data, 6, 3, 1}, pv = {red, 8, 5, 1};
    const uint8_t expected[] = {6,8,9,11,18,20,21,23,3,5,10,12};
    assert(pack_i420(py, pu, pv, 6, 4, 0, out, 12, 4, 2));
    assert(!memcmp(out, expected, sizeof expected));
}

static void bounds_test(void) {
    uint8_t out[12] = {0};
    struct plane planes[] = {y, u, v};
    for (int i = 0; i < 3; ++i) {
        struct plane saved = planes[i];
        planes[i].bytes = i == 0 ? 9 : 2;
        assert(!pack_i420(planes[0], planes[1], planes[2], 4, 2, 0, out, 12, 4, 2));
        planes[i] = saved;
        planes[i].row = 1;
        assert(!pack_i420(planes[0], planes[1], planes[2], 4, 2, 90, out, 12, 2, 4));
        planes[i] = saved;
        planes[i].step = 0;
        assert(!pack_i420(planes[0], planes[1], planes[2], 4, 2, 0, out, 12, 4, 2));
        planes[i] = saved;
    }
    assert(!pack_i420(y, u, v, 4, 2, 0, out, 11, 4, 2));
    assert(!pack_i420(y, u, v, 4, 2, 0, out, 12, 3, 2));
    assert(!pack_i420(y, u, v, 4, 2, 45, out, 12, 4, 2));
    assert(!pack_i420(y, u, v, 0, 2, 0, out, 12, 4, 2));
    assert(!pack_i420(y, u, v, INT_MAX, INT_MAX, 0, out, 12, 4, 2));
    assert(!pack_i420(y, u, v, 4, 2, 0, out, 12, INT_MAX - 1, INT_MAX - 1));
    for (int i = 0; i < 12; ++i) assert(!out[i]);
}

int main(void) {
    rotation_test();
    scaling_test();
    bounds_test();
    puts("camera_i420 PASS");
    return 0;
}
