#include <vulkan/vulkan.h>
#include <stdio.h>
#include <stdint.h>
#include <time.h>
#include <string.h>
#define OK(x) do { VkResult result=(x); if(result){fprintf(stderr,"%s -> %d\n",#x,result);return 1;} } while(0)
int main(void) {
 VkInstance instance;
 VkApplicationInfo app={.sType=VK_STRUCTURE_TYPE_APPLICATION_INFO,.apiVersion=VK_API_VERSION_1_2};
 VkInstanceCreateInfo ic={.sType=VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,.pApplicationInfo=&app};
 OK(vkCreateInstance(&ic,0,&instance));
 uint32_t n=1; VkPhysicalDevice physical;
 VkResult enumeration=vkEnumeratePhysicalDevices(instance,&n,&physical);
 if(enumeration || n!=1)return 2;
 VkPhysicalDeviceProperties props; vkGetPhysicalDeviceProperties(physical,&props);
 printf("device=%s vendor=%04x\n",props.deviceName,props.vendorID);
 if(props.deviceType==VK_PHYSICAL_DEVICE_TYPE_CPU)return 3;
 VkQueueFamilyProperties queues[32]; n=32;
 vkGetPhysicalDeviceQueueFamilyProperties(physical,&n,queues);
 uint32_t family=0; while(family<n && !(queues[family].queueFlags&VK_QUEUE_GRAPHICS_BIT))family++;
 if(family==n)return 4;
 float priority=1; VkDevice device;
 VkDeviceQueueCreateInfo qi={.sType=VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,.queueFamilyIndex=family,.queueCount=1,.pQueuePriorities=&priority};
 VkDeviceCreateInfo di={.sType=VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,.queueCreateInfoCount=1,.pQueueCreateInfos=&qi};
 OK(vkCreateDevice(physical,&di,0,&device));
 VkQueue queue; vkGetDeviceQueue(device,family,0,&queue);
 VkBuffer buffer;
 VkBufferCreateInfo bi={.sType=VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,.size=1048576,.usage=VK_BUFFER_USAGE_TRANSFER_DST_BIT};
 OK(vkCreateBuffer(device,&bi,0,&buffer));
 VkMemoryRequirements req; vkGetBufferMemoryRequirements(device,buffer,&req);
 VkPhysicalDeviceMemoryProperties mem; vkGetPhysicalDeviceMemoryProperties(physical,&mem);
 uint32_t type=0;
 while(type<mem.memoryTypeCount && (!(req.memoryTypeBits&(1u<<type)) || !(mem.memoryTypes[type].propertyFlags&VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)))type++;
 if(type==mem.memoryTypeCount)return 5;
 VkMemoryAllocateInfo ai={.sType=VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,.allocationSize=req.size,.memoryTypeIndex=type};
 VkDeviceMemory memory; OK(vkAllocateMemory(device,&ai,0,&memory));
 OK(vkBindBufferMemory(device,buffer,memory,0));
 void *mapped; OK(vkMapMemory(device,memory,0,VK_WHOLE_SIZE,0,&mapped));
 VkMappedMemoryRange range={.sType=VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,.memory=memory,.size=VK_WHOLE_SIZE};
 VkCommandPool pool; VkCommandPoolCreateInfo pi={.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,.queueFamilyIndex=family};
 OK(vkCreateCommandPool(device,&pi,0,&pool));
 VkCommandBuffer cmd; VkCommandBufferAllocateInfo ci={.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,.commandPool=pool,.commandBufferCount=1};
 OK(vkAllocateCommandBuffers(device,&ci,&cmd));
 VkFence fence; VkFenceCreateInfo fi={.sType=VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
 OK(vkCreateFence(device,&fi,0,&fence));
 VkCommandBufferBeginInfo begin={.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
 VkSubmitInfo submit={.sType=VK_STRUCTURE_TYPE_SUBMIT_INFO,.commandBufferCount=1,.pCommandBuffers=&cmd};
 double total=0;
 for(uint32_t i=0;i<120;i++){
  uint32_t pattern=0xa02bc700+i;
  OK(vkResetCommandBuffer(cmd,0)); OK(vkBeginCommandBuffer(cmd,&begin));
  vkCmdFillBuffer(cmd,buffer,0,1048576,pattern);
  VkMemoryBarrier barrier={.sType=VK_STRUCTURE_TYPE_MEMORY_BARRIER,.srcAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT,.dstAccessMask=VK_ACCESS_HOST_READ_BIT};
  vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,1,&barrier,0,0,0,0);
  OK(vkEndCommandBuffer(cmd)); OK(vkResetFences(device,1,&fence));
  struct timespec a,b; clock_gettime(CLOCK_MONOTONIC,&a);
  OK(vkQueueSubmit(queue,1,&submit,fence)); OK(vkWaitForFences(device,1,&fence,VK_TRUE,3000000000ull));
  clock_gettime(CLOCK_MONOTONIC,&b);
  if(i>=20)total+=(b.tv_sec-a.tv_sec)*1000.0+(b.tv_nsec-a.tv_nsec)/1e6;
  OK(vkInvalidateMappedMemoryRanges(device,1,&range));
  for(size_t j=0;j<262144;j++)if(((uint32_t*)mapped)[j]!=pattern){fprintf(stderr,"mismatch iteration %u word %zu\n",i,j);return 6;}
 }
 printf("PASS 120 x 1 MiB verified; mean submit+fence %.3f ms (100 measured)\n",total/100);
 vkDestroyFence(device,fence,0);vkDestroyCommandPool(device,pool,0);vkUnmapMemory(device,memory);
 vkDestroyBuffer(device,buffer,0);vkFreeMemory(device,memory,0);vkDestroyDevice(device,0);vkDestroyInstance(instance,0);
}

