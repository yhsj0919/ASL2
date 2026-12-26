#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <vulkan/vulkan.h>
static VkExtensionProperties *ext;
static uint32_t count;
static int has(const char *name) {
    for (uint32_t i=0;i<count;i++) if (!strcmp(name,ext[i].extensionName)) return 1;
    return 0;
}
#define CHECK(x) do { VkResult result=(x); if(result){fprintf(stderr,"%s: %d\n",#x,result);return 1;} } while(0)
int main(void) {
    VkApplicationInfo app={.sType=VK_STRUCTURE_TYPE_APPLICATION_INFO,.apiVersion=VK_API_VERSION_1_4};
    VkInstanceCreateInfo create={.sType=VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,.pApplicationInfo=&app};
    VkInstance instance;
    CHECK(vkCreateInstance(&create,NULL,&instance));
    uint32_t n=1;
    VkPhysicalDevice gpu;
    CHECK(vkEnumeratePhysicalDevices(instance,&n,&gpu));
    if(n!=1)return 2;
    VkPhysicalDeviceProperties prop;
    vkGetPhysicalDeviceProperties(gpu,&prop);
    uint32_t api=prop.apiVersion;
    printf("device,%s,%u\n",prop.deviceName,api);
    CHECK(vkEnumerateDeviceExtensionProperties(gpu,NULL,&count,NULL));
    ext=calloc(count,sizeof(*ext));
    if(!ext)return 3;
    CHECK(vkEnumerateDeviceExtensionProperties(gpu,NULL,&count,ext));
    for(uint32_t i=0;i<count;i++)printf("extension,%s,%u\n",ext[i].extensionName,ext[i].specVersion);
#include "vk-fields.inc"
    free(ext);
    vkDestroyInstance(instance,NULL);
    return 0;
}
