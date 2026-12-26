// JXA observes the test window without taking screenshots or recording other app names.
ObjC.import('AppKit');
ObjC.import('CoreGraphics');
function run(argv) {
    const pid = Number(argv[0]), path = argv[1];
    $.NSFileManager.defaultManager.createFileAtPathContentsAttributes(path, $(), $());
    const log = $.NSFileHandle.fileHandleForWritingAtPath(path);
    while (true) {
        $.NSRunLoop.currentRunLoop.runUntilDate($.NSDate.dateWithTimeIntervalSinceNow(0.8));
        const list = ObjC.deepUnwrap(ObjC.castRefToObject($.CGWindowListCopyWindowInfo(1, 0)));
        const screen = $.NSScreen.mainScreen.frame.size;
        const at = list.findIndex(w => {
            const b = w.kCGWindowBounds;
            return w.kCGWindowOwnerPID === pid && b.X === 0 && b.Y === 0 && b.Width === screen.width &&
                    b.Height === screen.height;
        });
        const covered = list.slice(0, at).some(w => w.kCGWindowOwnerPID !== pid && w.kCGWindowAlpha > 0);
        const front = $.NSWorkspace.sharedWorkspace.frontmostApplication.processIdentifier === pid;
        const row =
                JSON.stringify({time: Date.now(), front, fullscreen: at >= 0, good: at >= 0 && front && !covered});
        log.writeData($(row + '\n').dataUsingEncoding(4));
    }
}
