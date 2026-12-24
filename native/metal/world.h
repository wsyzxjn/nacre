#pragma once
#import <Metal/Metal.h>

typedef struct {
    uint64_t sequence;
    NSMutableArray *objects;
    id<MTLResidencySet> residency;
} NacreSlot;

#ifdef __cplusplus
extern "C" {
#endif
NacreSlot *nacre_slot(void);
MTLGPUAddress nacre_constants(const void *data, NSUInteger size);
id<MTL4Compiler> nacre_compiler(void);
id<MTL4ArgumentTable> nacre_table(MTLRenderStages stage);
id<MTL4RenderCommandEncoder> nacre_render(id<MTL4CommandBuffer> command, MTL4RenderPassDescriptor *pass);
void nacre_read(id<MTL4RenderCommandEncoder> encoder, id<MTLTexture> texture, MTLStages stages);
id<MTL4CommandBuffer> nacre_world(void *host, bool resumeMain);
id<MTL4RenderCommandEncoder> nacre_main(void *host, id<MTLTexture> color, id<MTLTexture> depth, bool load, bool loadDepth,
                                      id<MTLTexture> geometry, id<MTLTexture> albedo, id<MTLTexture> receiver,
                                      id<MTLTexture> record, id<MTLTexture> slope);
void nacre_fence(id<MTL4CommandBuffer> command);
void nacre_park(void *host);
// Leaves a draw that fills a whole image to the next pass over it. It reads the given color and depth, and may have
// a second output of its own.
void nacre_backdrop(id<MTLTexture> image, id<MTLTexture> beside, id<MTLTexture> color, id<MTLTexture> depth,
                    void (^draw)(id<MTL4RenderCommandEncoder>));
#ifdef __cplusplus
}
#endif
