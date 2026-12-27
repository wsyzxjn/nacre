#import <Cocoa/Cocoa.h>
// Transparent typographic elements for the film timeline. All coordinates in 1440p raster pixels.
static NSBitmapImageRep *bitmap;
static const int W = 2560;
static void start(int height) {
    bitmap = [[NSBitmapImageRep alloc] initWithBitmapDataPlanes:NULL
                                                     pixelsWide:W
                                                     pixelsHigh:height
                                                  bitsPerSample:8
                                                samplesPerPixel:4
                                                       hasAlpha:YES
                                                       isPlanar:NO
                                                 colorSpaceName:NSCalibratedRGBColorSpace
                                                   bitmapFormat:0
                                                    bytesPerRow:0
                                                   bitsPerPixel:0];
    memset(bitmap.bitmapData, 0, bitmap.bytesPerRow * height);
    [NSGraphicsContext saveGraphicsState];
    [NSGraphicsContext setCurrentContext:[NSGraphicsContext graphicsContextWithBitmapImageRep:bitmap]];
    CGContextSetShouldSmoothFonts(NSGraphicsContext.currentContext.CGContext, false);
}
static void end(NSString *id) {
    [NSGraphicsContext restoreGraphicsState];
    NSData *p = [bitmap representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
    if (![p writeToFile:[@"edit/" stringByAppendingString:[id stringByAppendingString:@".png"]] atomically:YES])
        abort();
    bitmap = nil;
}
static NSColor *paper(double a) { return [NSColor colorWithSRGBRed:0.99 green:0.996 blue:1 alpha:a]; }
static NSFont *face(NSString *family, double size) {
    NSFont *f = [NSFont fontWithName:family size:size];
    if (!f) {
        NSLog(@"missing %@", family);
        abort();
    }
    return f;
}
static CGFloat words(NSString *s, NSFont *f, NSColor *c, CGFloat k, CGFloat x, CGFloat base, CGFloat align,
                     BOOL shadow) {
    NSDictionary *a = @{
        NSFontAttributeName : f,
        NSKernAttributeName : @(k),
        NSForegroundColorAttributeName : c,
        NSLigatureAttributeName : @0
    };
    NSAttributedString *str = [[NSAttributedString alloc] initWithString:s attributes:a];
    CTLineRef l = CTLineCreateWithAttributedString((__bridge CFAttributedStringRef)str);
    CGFloat width = CTLineGetTypographicBounds(l, NULL, NULL, NULL) - k;
    CGContextRef g = NSGraphicsContext.currentContext.CGContext;
    CGContextSaveGState(g);
    if (shadow)
        CGContextSetShadowWithColor(g, CGSizeMake(0, -2), 7, [NSColor colorWithWhite:0 alpha:0.50].CGColor);
    CGContextSetTextMatrix(g, CGAffineTransformIdentity);
    CGContextSetTextPosition(g, x - align * width, base);
    CTLineDraw(l, g);
    CGContextRestoreGState(g);
    CFRelease(l);
    return width;
}
static void scrim() {
    start(580);
    CGFloat loc[] = {0, .24, .50, .78, 1};
    NSArray *stops = @[
        (__bridge id)[NSColor colorWithSRGBRed:.009 green:.020 blue:.044 alpha:.71].CGColor,
        (__bridge id)[NSColor colorWithSRGBRed:.01 green:.018 blue:.036 alpha:.49].CGColor,
        (__bridge id)[NSColor colorWithSRGBRed:.01 green:.018 blue:.036 alpha:.235].CGColor,
        (__bridge id)[NSColor colorWithSRGBRed:.01 green:.018 blue:.036 alpha:.05].CGColor,
        (__bridge id)[NSColor colorWithSRGBRed:.01 green:.018 blue:.036 alpha:0].CGColor
    ];
    CGGradientRef g = CGGradientCreateWithColors(NULL, (__bridge CFArrayRef)stops, loc);
    CGContextDrawLinearGradient(NSGraphicsContext.currentContext.CGContext, g, CGPointZero, CGPointMake(0, 580),
                                0);
    CGGradientRelease(g);
    end(@"scrim");
}
static void identity(double x, NSString *brand, NSString *look) {
    NSFont *face1 = face(@"AvenirNext-DemiBold", 52);
    NSFont *face2 = face(@"PingFangSC-Medium", 36);
    CGFloat spacing = 27;
    NSAttributedString *a = [[NSAttributedString alloc] initWithString:brand
                                                            attributes:@{
                                                                NSFontAttributeName : face1,
                                                                NSKernAttributeName : @(-.9)
                                                            }];
    NSAttributedString *b = [[NSAttributedString alloc] initWithString:look
                                                            attributes:@{
                                                                NSFontAttributeName : face2,
                                                                NSKernAttributeName : @(.2)
                                                            }];
    CGFloat total = a.size.width + b.size.width + spacing;
    if (total > 809) abort();
    CGFloat left = x - total / 2;
    CGFloat used = words(brand, face1, paper(1), -.9, left, 270, 0, YES);
    words(look, face2, paper(.90), .2, left + used + spacing, 271, 0, YES);
}
static void result(double x, NSNumber *fps) {
    NSFont *big = face(@"HelveticaNeue-Medium", 112);
    NSFont *small = face(@"AvenirNext-DemiBold", 42);
    NSString *digits = [NSString stringWithFormat:@"%.1f", fps.doubleValue];
    double val = [digits sizeWithAttributes:@{NSFontAttributeName : big, NSKernAttributeName : @(-3.8)}].width;
    double unit = [@"FPS" sizeWithAttributes:@{NSFontAttributeName : small, NSKernAttributeName : @1}].width;
    CGFloat a = x - (val + unit + 17) / 2;
    CGFloat used = words(digits, big, paper(1), -3.8, a, 154, 0, YES);
    words(@"FPS", small, paper(.98), 1, a + used + 17, 156, 0, YES);
}
int main(int argc, const char **argv) {
    @autoreleasepool {
        if (argc == 2 && !strcmp(argv[1], "--water")) {
            start(154);
            NSFont *label = face(@"PingFangSC-Medium", 42);
            words(@"修正前", label, paper(.98), 3, 72, 55, 0, YES);
            words(@"修正后", label, paper(.98), 3, W / 2 + 72, 55, 0, YES);
            words(@"2×  局部    ·    原速", face(@"PingFangSC-Medium", 34), paper(.95), 2, W - 72, 58, 1, YES);
            end(@"water");
            return 0;
        }
        start(180);
        words(@"多色动态光源", face(@"PingFangSC-Medium", 42), paper(.97), 6, 132, 38, 0, YES);
        end(@"lantern");
        if (argc == 1) return 0;
        start(168);
        NSFont *version = face(@"PingFangSC-Medium", 42);
        words(@"改动前", version, paper(.97), 4, 85, 68, 0, YES);
        words(@"改动后", version, paper(.97), 4, W - 85, 68, 1, YES);
        end(@"versions");
        if (!strcmp(argv[1], "--versions")) return 0;
        scrim();
        start(340);
        words(@"NACRE", face(@"AvenirNext-Medium", 122), paper(1), 45, W / 2, 126, .5, YES);
        end(@"intro");
        start(372);
        words(@"NACRE", face(@"AvenirNext-Medium", 157), paper(1), 47, W / 2, 166, .5, NO);
        words(@"METAL 4     /     APPLE SILICON", face(@"AvenirNext-Medium", 33),
              [NSColor colorWithSRGBRed:.75 green:.844 blue:1.0 alpha:1], 5, W / 2, 64, .5, NO);
        end(@"end");
        start(402);
        identity(426, @"Complementary Unbound", @"High");
        identity(1280, @"Nacre Metal", @"超极致");
        identity(2134, @"Photon", @"High");
        end(@"labels");
        NSData *data = [NSData dataWithContentsOfFile:@"edit/results.json"];
        if (!data) return 1;
        NSDictionary *v = [NSJSONSerialization JSONObjectWithData:data options:0 error:NULL];
        start(402);
        NSArray *keys = @[ @"unbound", @"nacre", @"photon" ];
        for (int i = 0; i < 3; i++) {
            NSNumber *fps = v[keys[i]][@"fps"];
            if (!fps || fps.doubleValue <= 0) abort();
            result(426 + i * 854, fps);
        }
        words([NSString stringWithFormat:@"%@     ·     原生 1440p     ·     16 区块     ·     无插帧      /      "
                                         @"三段飞行平均渲染帧率",
                                         [NSString stringWithUTF8String:argv[1]]],
              face(@"PingFangSC-Medium", 35), paper(.94), 1, 1280, 61, .5, YES);
        end(@"scores");
    }
    return 0;
}
