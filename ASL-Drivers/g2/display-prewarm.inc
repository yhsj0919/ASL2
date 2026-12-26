/* Allocations kept here have never been sent to a client or display layer. */
#define WARM_IMAGES 5
#define WARM_BUDGET (80u * 1024u * 1024u)

struct warm_request {
    struct display_buffers_request layout;
    pid_t pid;
};

static pthread_mutex_t warm_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_t warm_worker;
static bool warm_joinable;
static atomic_bool warm_worker_done;
static bool warm_started;
static atomic_bool warm_allowed;
static unsigned warm_generation;
static struct wl_event_source *warm_timer;
static struct warm_request warm_last, warm_pending, warm_key;
static AHardwareBuffer *warm_images[WARM_IMAGES];
static uint32_t warm_count;

void display_buffers_set_warm_allowed(bool allowed) {
    atomic_store(&warm_allowed, allowed);
}

static int64_t allocation_clock(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
}

static bool warm_matches(const struct warm_request *key,
                         const struct display_buffers_request *q, pid_t pid) {
    const struct display_buffers_request *k = &key->layout;
    return key->pid == pid && k->width == q->width && k->height == q->height &&
           k->format == q->format && k->stride == q->stride && k->size == q->size &&
           k->offset == q->offset && k->modifier == q->modifier;
}

static bool warm_supported(const struct display_buffers_request *q, uint32_t format) {
    return format == 5u && q->modifier == MOD_LINEAR && q->offset == 0 &&
           q->width > 0 && q->height > 0 && q->size > 0 &&
           q->size <= WARM_BUDGET / WARM_IMAGES;
}

static void warm_invalidate(void) {
    AHardwareBuffer *discard[WARM_IMAGES];
    pthread_mutex_lock(&warm_lock);
    const uint32_t count = warm_count;
    memcpy(discard, warm_images, count * sizeof(*discard));
    warm_count = 0;
    warm_generation++;
    pthread_mutex_unlock(&warm_lock);
    for (uint32_t i = 0; i < count; i++) AHardwareBuffer_release(discard[i]);
    if (count && getenv("NG_PRESENT_FENCE_TRACE"))
        droiddeck_log("layer", "NG gralloc reclaimed count=%u bytes=%llu", count,
                      (unsigned long long)count * warm_key.layout.size);
}

struct warm_job {
    struct warm_request request;
    unsigned generation;
};

static void *warm_allocate(void *opaque) {
    struct warm_job *job = opaque;
    const struct display_buffers_request *q = &job->request.layout;
    const AHardwareBuffer_Desc wanted = {
        .width = q->width, .height = q->height, .layers = 1, .format = 5u,
        .usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY | AHARDWAREBUFFER_USAGE_CPU_READ_RARELY};
    const int64_t start = allocation_clock();
    unsigned allocated = 0;
    for (unsigned i = 0; i < WARM_IMAGES; i++) {
        pthread_mutex_lock(&warm_lock);
        const bool cancelled = job->generation != warm_generation || !atomic_load(&warm_allowed);
        pthread_mutex_unlock(&warm_lock);
        if (cancelled) break;
        AHardwareBuffer *ahb = NULL;
        if (AHardwareBuffer_allocate(&wanted, &ahb) != 0 || !ahb) break;
        AHardwareBuffer_Desc got;
        AHardwareBuffer_describe(ahb, &got);
        pthread_mutex_lock(&warm_lock);
        if (job->generation == warm_generation && atomic_load(&warm_allowed) &&
            (uint64_t)got.stride * 4 == q->stride) {
            warm_images[warm_count++] = ahb;
            allocated++;
            ahb = NULL;
        }
        pthread_mutex_unlock(&warm_lock);
        if (ahb) {
            AHardwareBuffer_release(ahb);
            break;
        }
    }
    if (getenv("NG_PRESENT_FENCE_TRACE"))
        droiddeck_log("layer", "NG gralloc warm %ux%u count=%u ms=%.2f",
                      q->width, q->height, allocated, (allocation_clock() - start) / 1e6);
    free(job);
    atomic_store(&warm_worker_done, true);
    return NULL;
}

static int warm_on_timer(void *unused) {
    if (warm_joinable) {
        /* The previous job may still be in gralloc. Do not wait on the compositor. */
        if (!atomic_load(&warm_worker_done)) {
            wl_event_source_timer_update(warm_timer, 50);
            return 0;
        }
        pthread_join(warm_worker, NULL);
        warm_joinable = false;
    }
    if (!warm_pending.pid || !atomic_load(&warm_allowed)) {
        if (warm_started) warm_invalidate();
        warm_started = false;
        if (warm_pending.pid) wl_event_source_timer_update(warm_timer, 1000);
        return 0;
    }
    if (warm_started) {
        wl_event_source_timer_update(warm_timer, 1000);
        return 0;
    }
    struct warm_job *job = malloc(sizeof(*job));
    if (!job) return 0;
    pthread_mutex_lock(&warm_lock);
    warm_key = warm_pending;
    *job = (struct warm_job){.request = warm_pending, .generation = warm_generation};
    pthread_mutex_unlock(&warm_lock);
    atomic_store(&warm_worker_done, false);
    if (pthread_create(&warm_worker, NULL, warm_allocate, job) != 0) {
        free(job);
        return 0;
    }
    warm_joinable = true;
    warm_started = true;
    wl_event_source_timer_update(warm_timer, 1000);
    return 0;
}

static void warm_observe(const struct display_buffers_request *q, pid_t pid, uint32_t format) {
    if (!getenv("NG_FUSION_RESIZE_WARM") || pid <= 0 ||
        format != 5u || q->modifier != MOD_LINEAR || q->offset != 0) return;
    if (warm_matches(&warm_last, q, pid)) return;
    if (warm_last.pid == pid && warm_supported(&warm_last.layout, 5u) &&
        q->format == warm_last.layout.format &&
        q->width >= warm_last.layout.width && q->height >= warm_last.layout.height &&
        q->size > warm_last.layout.size) {
        if (!warm_timer) warm_timer = wl_event_loop_add_timer(g_loop, warm_on_timer, NULL);
        if (warm_timer) {
            warm_invalidate();
            warm_pending = warm_last;
            warm_started = false;
            wl_event_source_timer_update(warm_timer, 400);
        }
    } else if (warm_pending.pid) {
        /* The return has started, or a different layout superseded the target.
         * Allow the current requests to take their entries, then drop leftovers. */
        memset(&warm_pending, 0, sizeof(warm_pending));
        if (warm_timer) wl_event_source_timer_update(warm_timer, 200);
    }
    warm_last = (struct warm_request){.layout = *q, .pid = pid};
}

static AHardwareBuffer *warm_take(const struct display_buffers_request *q, pid_t pid, int *fd) {
    AHardwareBuffer *ahb = NULL;
    pthread_mutex_lock(&warm_lock);
    if (atomic_load(&warm_allowed) && warm_count && warm_matches(&warm_key, q, pid))
        ahb = warm_images[--warm_count];
    pthread_mutex_unlock(&warm_lock);
    if (!ahb) return NULL;
    *fd = sc_layer_ahb_fd(ahb, q->size);
    if (*fd >= 0) return ahb;
    AHardwareBuffer_release(ahb);
    return NULL;
}

static void warm_shutdown(void) {
    if (warm_timer) wl_event_source_remove(warm_timer);
    warm_timer = NULL;
    warm_invalidate();
    if (warm_joinable) pthread_join(warm_worker, NULL);
    warm_joinable = false;
    warm_started = false;
    memset(&warm_pending, 0, sizeof(warm_pending));
    memset(&warm_last, 0, sizeof(warm_last));
}
