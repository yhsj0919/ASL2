// Camera2 YUV_420_888 -> I420. No intermediate frame or platform page-size assumptions.
#include <stddef.h>
#include <stdint.h>
#include <string.h>

struct plane {
    const uint8_t *data;
    size_t bytes;
    int row, step;
};

static int valid_plane(struct plane p, int w, int h) {
    if (!p.data || p.row <= 0 || p.step <= 0 || p.bytes > PTRDIFF_MAX) return 0;
    // Camera2 可省略最后一行的尾部填充。交错 UV 的第二个视图也可能短一字节，
    // 因此分别验证最后一个真实采样点，不能按 rowStride * height 读取。
    uint64_t last = (uint64_t)(w - 1) * p.step;
    return last < (uint64_t)p.row && (uint64_t)(h - 1) * p.row + last < p.bytes;
}

static void draw_plane(struct plane p, int w, int h, int rotation,
                       uint8_t *dst, int pitch, int dw, int dh) {
    // 从旋转后画面的左上角反向寻址。负步长只用于已验证的平面内，不翻转前摄。
    const uint8_t *origin = p.data;
    ptrdiff_t dx = p.step, dy = p.row;
    if (rotation == 90 || rotation == 180) {
        origin += (h - 1) * dy;
        dy = -dy;
    }
    if (rotation == 180 || rotation == 270) {
        origin += (w - 1) * dx;
        dx = -dx;
    }
    if (rotation == 90 || rotation == 270) {
        ptrdiff_t tmp = dx; dx = dy; dy = tmp;
        int side = w; w = h; h = side;
    }
    for (int y = 0; y < dh; ++y) {
        size_t sy = ((2ull * y + 1) * h) / (2ull * dh);
        const uint8_t *src = origin + (ptrdiff_t)sy * dy;
        uint8_t *row = dst + (size_t)y * pitch;
        if (w == dw) {
            if (dx == 1) memcpy(row, src, dw);
            else for (int x = 0; x < dw; ++x) row[x] = src[x * dx];
        } else {
            // 以目标像素中心取样。用商和余数递推，避免每个像素一次除法和定点累积误差。
            unsigned step = (unsigned)w / dw, rem = (unsigned)w % dw;
            unsigned sx = (unsigned)(w / 2) / dw, err = (unsigned)(w / 2) % dw;
            for (int x = 0; x < dw; ++x) {
                row[x] = src[(ptrdiff_t)sx * dx];
                sx += step;
                err += rem;
                if (err >= (unsigned)dw) { err -= dw; ++sx; }
            }
        }
    }
}

static int pack_i420(struct plane y, struct plane u, struct plane v,
                     int w, int h, int rotation, uint8_t *dst, size_t bytes, int ow, int oh) {
    if (!dst || w <= 0 || h <= 0 || ow <= 0 || oh <= 0 || ((ow | oh) & 1)) return 0;
    if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) return 0;
    uint64_t pixels = (uint64_t)ow * oh;
    int cw = w / 2 + w % 2, ch = h / 2 + h % 2;
    if (pixels + pixels / 2 > bytes || !valid_plane(y, w, h) ||
        !valid_plane(u, cw, ch) || !valid_plane(v, cw, ch)) return 0;

    uint8_t *du = dst + pixels, *dv = du + pixels / 4;
    if (rotation == 0 && w == ow && h == oh && y.step == 1 && u.step == 2 && v.step == 2) {
        // 常见 NV12/NV21 布局。只读各平面自己的采样点，不假定二者相邻或某一顺序。
        for (int i = 0; i < h; ++i)
            memcpy(dst + (size_t)i * w, y.data + (size_t)i * y.row, w);
        for (int i = 0; i < ch; ++i) {
            const uint8_t *su = u.data + (size_t)i * u.row, *sv = v.data + (size_t)i * v.row;
            for (int x = 0; x < cw; ++x) {
                *du++ = su[2 * x];
                *dv++ = sv[2 * x];
            }
        }
        return 1;
    }

    int swap = rotation == 90 || rotation == 270;
    int rw = swap ? h : w, rh = swap ? w : h;
    int dw = ow, dh = oh;
    // 客体协商的分辨率可与传感器方向不同，保持全幅并四舍五入到最近的 2×2 色度块。
    if ((int64_t)rw * oh > (int64_t)rh * ow)
        dh = (int)((((int64_t)rh * ow + rw) / rw) & ~1ll);
    else
        dw = (int)((((int64_t)rw * oh + rh) / rh) & ~1ll);
    if (dw < 2) dw = 2;
    if (dh < 2) dh = 2;
    int left = (ow - dw) / 2, top = (oh - dh) / 2;
    if (left || top) {
        memset(dst, 16, pixels);
        memset(du, 128, pixels / 2);
    }
    size_t chroma = (size_t)(top / 2) * (ow / 2) + left / 2;
    draw_plane(y, w, h, rotation, dst + (size_t)top * ow + left, ow, dw, dh);
    draw_plane(u, cw, ch, rotation, du + chroma, ow / 2, dw / 2, dh / 2);
    draw_plane(v, cw, ch, rotation, dv + chroma, ow / 2, dw / 2, dh / 2);
    return 1;
}

#ifndef NG_CAMERA_UNIT_TEST
#include <jni.h>

static struct plane direct_plane(JNIEnv *env, jobject buffer, jint row, jint step) {
    if (!buffer) return (struct plane){0};
    jlong bytes = (*env)->GetDirectBufferCapacity(env, buffer);
    if (bytes <= 0 || bytes > PTRDIFF_MAX) return (struct plane){0};
    return (struct plane){(*env)->GetDirectBufferAddress(env, buffer), (size_t)bytes, row, step};
}

JNIEXPORT jboolean JNICALL Java_dev_asl_ng_runtime_GuestCamera_packI420(
        JNIEnv *env, jobject self, jobject y, jint ys, jint yp, jobject u, jint us, jint up,
        jobject v, jint vs, jint vp, jint width, jint height, jint rotation,
        jbyteArray dst, jint outWidth, jint outHeight) {
    (void)self;
    if (!dst) return JNI_FALSE;
    struct plane py = direct_plane(env, y, ys, yp);
    struct plane pu = direct_plane(env, u, us, up);
    struct plane pv = direct_plane(env, v, vs, vp);
    jsize bytes = (*env)->GetArrayLength(env, dst);
    // 输入为已 slice 的直接缓冲。临界区只打包像素，不调用 JNI、不阻塞等待设备。
    void *out = (*env)->GetPrimitiveArrayCritical(env, dst, NULL);
    if (!out) return JNI_FALSE;
    int ok = pack_i420(py, pu, pv, width, height, rotation, out, bytes, outWidth, outHeight);
    (*env)->ReleasePrimitiveArrayCritical(env, dst, out, ok ? 0 : JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}
#endif
