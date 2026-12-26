/* Optional acceptance-only loader instrumentation for a single-device client. */
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vulkan.h>

static PFN_vkCreateSwapchainKHR create_swapchain;
static PFN_vkDestroySwapchainKHR destroy_swapchain;
static PFN_vkDeviceWaitIdle wait_idle;
static PFN_vkQueuePresentKHR queue_present;
static PFN_vkGetInstanceProcAddr get_instance_proc;
static PFN_vkGetDeviceProcAddr get_device_proc;
static int first_present;

extern void *dlvsym(void *handle, const char *name, const char *version);

static void *lookup(void *handle, const char *name) {
    void *(*run)(void *, const char *) = dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.34");
    return run ? run(handle, name) : NULL;
}

static void log_step(const char *event, unsigned width, unsigned height, int result) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return;
    char line[160];
    int length = snprintf(line, sizeof(line), "NG VK %s ns=%lld extent=%ux%u result=%d\n",
        event, (long long)ts.tv_sec * 1000000000 + ts.tv_nsec, width, height, result);
    if (length > 0 && length < (int)sizeof(line)) write(STDERR_FILENO, line, length);
}

VKAPI_ATTR VkResult VKAPI_CALL vkCreateSwapchainKHR(VkDevice device,
        const VkSwapchainCreateInfoKHR *info, const VkAllocationCallbacks *allocator,
        VkSwapchainKHR *swapchain) {
    PFN_vkCreateSwapchainKHR run = create_swapchain ? create_swapchain :
        (PFN_vkCreateSwapchainKHR)lookup(RTLD_NEXT, "vkCreateSwapchainKHR");
    log_step("create-begin", info->imageExtent.width, info->imageExtent.height, 0);
    VkResult result = run(device, info, allocator, swapchain);
    log_step("create-end", info->imageExtent.width, info->imageExtent.height, result);
    first_present = result == VK_SUCCESS;
    return result;
}

VKAPI_ATTR void VKAPI_CALL vkDestroySwapchainKHR(VkDevice device, VkSwapchainKHR swapchain,
        const VkAllocationCallbacks *allocator) {
    PFN_vkDestroySwapchainKHR run = destroy_swapchain ? destroy_swapchain :
        (PFN_vkDestroySwapchainKHR)lookup(RTLD_NEXT, "vkDestroySwapchainKHR");
    log_step("destroy-begin", 0, 0, 0);
    run(device, swapchain, allocator);
    log_step("destroy-end", 0, 0, 0);
}

VKAPI_ATTR VkResult VKAPI_CALL vkDeviceWaitIdle(VkDevice device) {
    PFN_vkDeviceWaitIdle run = wait_idle ? wait_idle :
        (PFN_vkDeviceWaitIdle)lookup(RTLD_NEXT, "vkDeviceWaitIdle");
    log_step("idle-begin", 0, 0, 0);
    VkResult result = run(device);
    log_step("idle-end", 0, 0, result);
    return result;
}

VKAPI_ATTR VkResult VKAPI_CALL vkQueuePresentKHR(VkQueue queue, const VkPresentInfoKHR *present) {
    PFN_vkQueuePresentKHR run = queue_present ? queue_present :
        (PFN_vkQueuePresentKHR)lookup(RTLD_NEXT, "vkQueuePresentKHR");
    if (first_present) log_step("first-present-begin", 0, 0, 0);
    VkResult result = run(queue, present);
    if (first_present || result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_SUBOPTIMAL_KHR)
        log_step(first_present ? "first-present-end" : "present-resize", 0, 0, result);
    first_present = 0;
    return result;
}

static PFN_vkVoidFunction wrap(const char *name, PFN_vkVoidFunction function) {
    if (!function) return NULL;
#define WRAP(symbol, slot) if (!strcmp(name, #symbol)) { slot = (PFN_##symbol)function; return (PFN_vkVoidFunction)symbol; }
    WRAP(vkCreateSwapchainKHR, create_swapchain)
    WRAP(vkDestroySwapchainKHR, destroy_swapchain)
    WRAP(vkDeviceWaitIdle, wait_idle)
    WRAP(vkQueuePresentKHR, queue_present)
    WRAP(vkGetInstanceProcAddr, get_instance_proc)
    WRAP(vkGetDeviceProcAddr, get_device_proc)
#undef WRAP
    return function;
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetInstanceProcAddr(VkInstance instance, const char *name) {
    PFN_vkGetInstanceProcAddr run = get_instance_proc ? get_instance_proc :
        (PFN_vkGetInstanceProcAddr)lookup(RTLD_NEXT, "vkGetInstanceProcAddr");
    return wrap(name, run(instance, name));
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetDeviceProcAddr(VkDevice device, const char *name) {
    PFN_vkGetDeviceProcAddr run = get_device_proc ? get_device_proc :
        (PFN_vkGetDeviceProcAddr)lookup(RTLD_NEXT, "vkGetDeviceProcAddr");
    return wrap(name, run(device, name));
}

void *dlsym(void *handle, const char *name) {
    void *address = lookup(handle, name);
    return strncmp(name, "vk", 2) == 0 ? (void *)wrap(name, (PFN_vkVoidFunction)address) : address;
}
