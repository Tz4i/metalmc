// Step A test for the KosmicKrisp patch: import an MTLTexture into Vulkan
// (VK_EXTERNAL_MEMORY_HANDLE_TYPE_MTLTEXTURE_BIT_EXT) and check pixels in both directions.
//   1. Vulkan clears the imported image, Metal reads the texture back.
//   2. Metal clears the texture in a render pass, Vulkan copies the image to a buffer.
// CPU waits only (vkQueueWaitIdle / waitUntilCompleted); GPU sync comes later.
#import <Metal/Metal.h>
#define VK_USE_PLATFORM_METAL_EXT
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define W 256
#define H 256
#define CHECK(x) do { VkResult r_ = (x); if (r_ != VK_SUCCESS) { printf("FAIL: %s -> %d\n", #x, r_); exit(1); } } while (0)

static VkDevice dev;
static VkPhysicalDevice pdev;
static VkQueue queue;
static VkCommandPool pool;

static uint32_t memType(uint32_t bits, VkMemoryPropertyFlags want) {
    VkPhysicalDeviceMemoryProperties mp; vkGetPhysicalDeviceMemoryProperties(pdev, &mp);
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) return i;
    printf("FAIL: no memory type\n"); exit(1);
}

static VkCommandBuffer beginCmd(void) {
    VkCommandBufferAllocateInfo ai = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, NULL, pool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1 };
    VkCommandBuffer cb; CHECK(vkAllocateCommandBuffers(dev, &ai, &cb));
    VkCommandBufferBeginInfo bi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, NULL, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
    CHECK(vkBeginCommandBuffer(cb, &bi));
    return cb;
}
static void submitWait(VkCommandBuffer cb) {
    CHECK(vkEndCommandBuffer(cb));
    VkSubmitInfo si = { VK_STRUCTURE_TYPE_SUBMIT_INFO }; si.commandBufferCount = 1; si.pCommandBuffers = &cb;
    CHECK(vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE)); CHECK(vkQueueWaitIdle(queue));
    vkFreeCommandBuffers(dev, pool, 1, &cb);
}
static void barrier(VkCommandBuffer cb, VkImage img, VkImageLayout from, VkImageLayout to) {
    VkImageMemoryBarrier b = { VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER };
    b.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT; b.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    b.oldLayout = from; b.newLayout = to; b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = img; b.subresourceRange = (VkImageSubresourceRange){ VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 1, &b);
}
static int checkPixels(const uint8_t *px, const uint8_t want[4], const char *what) {
    int bad = 0;
    for (int i = 0; i < W * H; i++)
        for (int c = 0; c < 4; c++)
            if (abs(px[i * 4 + c] - want[c]) > 1) { if (!bad) printf("  first bad pixel %d: %d %d %d %d\n", i, px[i*4], px[i*4+1], px[i*4+2], px[i*4+3]); bad++; break; }
    printf("%s: %s (expected %d %d %d %d, got %d %d %d %d at 0, %d bad pixels)\n", what, bad ? "FAIL" : "OK",
        want[0], want[1], want[2], want[3], px[0], px[1], px[2], px[3], bad);
    return bad == 0;
}

int main(void) {
    @autoreleasepool {
    // --- Metal side: the texture MetalMC would own
    id<MTLDevice> mtl = MTLCreateSystemDefaultDevice();
    id<MTLCommandQueue> mq = [mtl newCommandQueue];
    MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm width:W height:H mipmapped:NO];
    td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead | MTLTextureUsageShaderWrite | MTLTextureUsagePixelFormatView;
    td.storageMode = MTLStorageModePrivate;
    id<MTLTexture> tex = [mtl newTextureWithDescriptor:td];
    printf("Metal: %s, texture %p\n", mtl.name.UTF8String, tex);

    // --- Vulkan instance/device on KosmicKrisp
    VkApplicationInfo app = { VK_STRUCTURE_TYPE_APPLICATION_INFO, NULL, "vk_import_test", 1, NULL, 0, VK_API_VERSION_1_3 };
    VkInstanceCreateInfo ici = { VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, NULL, 0, &app };
    VkInstance inst; CHECK(vkCreateInstance(&ici, NULL, &inst));
    uint32_t n = 1; vkEnumeratePhysicalDevices(inst, &n, &pdev);
    if (!n) { printf("FAIL: no Vulkan device\n"); return 1; }
    VkPhysicalDeviceProperties pp; vkGetPhysicalDeviceProperties(pdev, &pp);
    printf("Vulkan: %s\n", pp.deviceName);
    float prio = 1;
    VkDeviceQueueCreateInfo qci = { VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, NULL, 0, 0, 1, &prio };
    const char *exts[] = { "VK_EXT_external_memory_metal" };
    VkDeviceCreateInfo dci = { VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, NULL, 0, 1, &qci, 0, NULL, 1, exts };
    CHECK(vkCreateDevice(pdev, &dci, NULL, &dev));
    vkGetDeviceQueue(dev, 0, 0, &queue);
    VkCommandPoolCreateInfo pci = { VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, NULL, 0, 0 };
    CHECK(vkCreateCommandPool(dev, &pci, NULL, &pool));
    PFN_vkGetMemoryMetalHandleEXT getHandle = (PFN_vkGetMemoryMetalHandleEXT)vkGetDeviceProcAddr(dev, "vkGetMemoryMetalHandleEXT");

    // --- what the driver says about MTLTexture import
    VkImageUsageFlags usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
                              VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    VkPhysicalDeviceExternalImageFormatInfo efi = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO, NULL,
        VK_EXTERNAL_MEMORY_HANDLE_TYPE_MTLTEXTURE_BIT_EXT };
    VkPhysicalDeviceImageFormatInfo2 fi = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2, &efi,
        VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_TYPE_2D, VK_IMAGE_TILING_OPTIMAL, usage, 0 };
    VkExternalImageFormatProperties efp = { VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES };
    VkImageFormatProperties2 fp = { VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2, &efp };
    CHECK(vkGetPhysicalDeviceImageFormatProperties2(pdev, &fi, &fp));
    VkExternalMemoryFeatureFlags f = efp.externalMemoryProperties.externalMemoryFeatures;
    printf("format query: importable=%d exportable=%d dedicated_only=%d\n",
        !!(f & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT), !!(f & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT),
        !!(f & VK_EXTERNAL_MEMORY_FEATURE_DEDICATED_ONLY_BIT));

    // --- import
    VkExternalMemoryImageCreateInfo emi = { VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO, NULL,
        VK_EXTERNAL_MEMORY_HANDLE_TYPE_MTLTEXTURE_BIT_EXT };
    VkImageCreateInfo imci = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &emi, 0, VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM,
        { W, H, 1 }, 1, 1, VK_SAMPLE_COUNT_1_BIT, VK_IMAGE_TILING_OPTIMAL, usage, VK_SHARING_MODE_EXCLUSIVE, 0, NULL,
        VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage img; CHECK(vkCreateImage(dev, &imci, NULL, &img));
    VkMemoryRequirements req; vkGetImageMemoryRequirements(dev, img, &req);
    VkMemoryDedicatedAllocateInfo ded = { VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, NULL, img, VK_NULL_HANDLE };
    VkImportMemoryMetalHandleInfoEXT imp = { VK_STRUCTURE_TYPE_IMPORT_MEMORY_METAL_HANDLE_INFO_EXT, &ded,
        VK_EXTERNAL_MEMORY_HANDLE_TYPE_MTLTEXTURE_BIT_EXT, (__bridge void *)tex };
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &imp, req.size, memType(req.memoryTypeBits, 0) };
    VkDeviceMemory mem; CHECK(vkAllocateMemory(dev, &mai, NULL, &mem));
    CHECK(vkBindImageMemory(dev, img, mem, 0));
    void *back = NULL;
    VkMemoryGetMetalHandleInfoEXT ghi = { VK_STRUCTURE_TYPE_MEMORY_GET_METAL_HANDLE_INFO_EXT, NULL, mem,
        VK_EXTERNAL_MEMORY_HANDLE_TYPE_MTLTEXTURE_BIT_EXT };
    CHECK(getHandle(dev, &ghi, &back));
    printf("import: OK, exported handle is the same texture: %s\n", back == (__bridge void *)tex ? "yes" : "NO");

    int ok = 1;
    uint8_t *px = malloc(W * H * 4);

    // --- 1. Vulkan clears, Metal reads
    VkCommandBuffer cb = beginCmd();
    barrier(cb, img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
    VkClearColorValue cc = { .float32 = { 0.25f, 0.5f, 0.75f, 1.0f } };
    VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
    vkCmdClearColorImage(cb, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &cc, 1, &rng);
    barrier(cb, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
    submitWait(cb);
    id<MTLBuffer> rb = [mtl newBufferWithLength:W * H * 4 options:MTLResourceStorageModeShared];
    id<MTLCommandBuffer> mcb = [mq commandBuffer];
    id<MTLBlitCommandEncoder> blit = [mcb blitCommandEncoder];
    [blit copyFromTexture:tex sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(W, H, 1)
                 toBuffer:rb destinationOffset:0 destinationBytesPerRow:W * 4 destinationBytesPerImage:W * H * 4];
    [blit endEncoding]; [mcb commit]; [mcb waitUntilCompleted];
    const uint8_t want1[4] = { 64, 128, 191, 255 };
    ok &= checkPixels(rb.contents, want1, "1. Vulkan clear -> Metal read");

    // --- 2. Metal clears, Vulkan reads
    MTLRenderPassDescriptor *rp = [MTLRenderPassDescriptor renderPassDescriptor];
    rp.colorAttachments[0].texture = tex; rp.colorAttachments[0].loadAction = MTLLoadActionClear;
    rp.colorAttachments[0].storeAction = MTLStoreActionStore; rp.colorAttachments[0].clearColor = MTLClearColorMake(1, 0.5, 0, 1);
    mcb = [mq commandBuffer]; [[mcb renderCommandEncoderWithDescriptor:rp] endEncoding]; [mcb commit]; [mcb waitUntilCompleted];
    VkBufferCreateInfo bci = { VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, NULL, 0, W * H * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT };
    VkBuffer buf; CHECK(vkCreateBuffer(dev, &bci, NULL, &buf));
    VkMemoryRequirements breq; vkGetBufferMemoryRequirements(dev, buf, &breq);
    VkMemoryAllocateInfo bai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, NULL, breq.size,
        memType(breq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) };
    VkDeviceMemory bmem; CHECK(vkAllocateMemory(dev, &bai, NULL, &bmem)); CHECK(vkBindBufferMemory(dev, buf, bmem, 0));
    cb = beginCmd();
    barrier(cb, img, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
    VkBufferImageCopy reg = { 0, 0, 0, { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, { 0, 0, 0 }, { W, H, 1 } };
    vkCmdCopyImageToBuffer(cb, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buf, 1, &reg);
    submitWait(cb);
    void *map; CHECK(vkMapMemory(dev, bmem, 0, VK_WHOLE_SIZE, 0, &map));
    const uint8_t want2[4] = { 255, 128, 0, 255 };
    ok &= checkPixels(map, want2, "2. Metal clear -> Vulkan read");
    vkUnmapMemory(dev, bmem);

    // --- 3. A texture that doesn't match must be refused, not used
    MTLTextureDescriptor *td2 = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:W height:H mipmapped:NO];
    td2.usage = td.usage; td2.storageMode = MTLStorageModePrivate;
    id<MTLTexture> wrong = [mtl newTextureWithDescriptor:td2];
    VkImage img2; CHECK(vkCreateImage(dev, &imci, NULL, &img2));
    ded.image = img2; imp.handle = (__bridge void *)wrong;
    VkDeviceMemory mem2; CHECK(vkAllocateMemory(dev, &mai, NULL, &mem2));
    VkResult r = vkBindImageMemory(dev, img2, mem2, 0);
    printf("3. mismatched texture (BGRA vs RGBA): %s (bind returned %d)\n", r != VK_SUCCESS ? "OK, refused" : "FAIL, accepted", r);
    ok &= r != VK_SUCCESS;
    vkDestroyImage(dev, img2, NULL); vkFreeMemory(dev, mem2, NULL);

    vkDestroyBuffer(dev, buf, NULL); vkFreeMemory(dev, bmem, NULL);
    vkDestroyImage(dev, img, NULL); vkFreeMemory(dev, mem, NULL);
    vkDestroyCommandPool(dev, pool, NULL); vkDestroyDevice(dev, NULL); vkDestroyInstance(inst, NULL);
    free(px);
    printf("%s\n", ok ? "ALL OK" : "SOME TESTS FAILED");
    return ok ? 0 : 1;
    }
}
