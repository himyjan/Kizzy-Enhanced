path = "feature_rpc_base/src/main/java/com/himyjan/kizzy/feature_rpc_base/services/services/MediaRpcService.kt"
with open(path, 'r') as f:
    content = f.read()

target = b'startOffset = startMs.milliseconds,'
replacement = b'startOffset = (System.currentTimeMillis() - startMs).milliseconds,'

count = content.count(target.encode())
if count > 0:
    content = content.replace(target, replacement, 1)
    with open(path, 'w') as f:
        f.write(content)
    print('MediaRpcService.kt: fixed')
else:
    print('MediaRpcService.kt: target not found')

path2 = 'feature_rpc_base/src/main/java/com/himyjan/kizzy/feature_rpc_base/services/services/AppDetectionService.kt'
with open(path2, 'r') as f:
    content2 = f.read()

old2 = b'startOffset = startMs.milliseconds,'
new2 = b'startOffset = (System.currentTimeMillis() - startMs).milliseconds,'
cnt2 = content2.count(old2)
if cnt2 > 0:
    content2 = content2.replace(old2, new2, 1)
    with open(path2, 'w') as f:
        f.write(content2)
    print('AppDetectionService.kt: fixed')
else:
    print('AppDetectionService.kt: target not found')

path3 = 'feature_rpc_base/src/main/java/com/himyjan/kizzy/feature_rpc_base/services/services/ManualRpc.kt'
with open(path3, 'r') as f:
    content3 = f.read()

old3 = b'startOffset = startMs.milliseconds,'
new3 = b'startOffset = (System.currentTimeMillis() - startMs).milliseconds,'
cnt3 = content3.count(old3)
if cnt3 > 0:
    content3 = content3.replace(old3, new3, 1)
    with open(path3, 'w') as f:
        f.write(content3)
    print('ManualRpc.kt: fixed')
else:
    print('ManualRpc.kt: target not found')

path4 = 'feature_rpc_base/src/main/java/com/himyjan/kizzy/feature_rpc_base/services/services/CustomRpcService.kt'
with open(path4, 'r') as f:
    content4 = f.read()

old4 = b'rpc.setStartOffsetMs(now - it)'
new4 = b'rpc.setStartOffsetMs(it)'
cnt4 = content4.count(old4)
if cnt4 > 0:
    content4 = content4.replace(old4, new4, 1)
    with open(path4, 'w') as f:
        f.write(content4)
    print('CustomRpcService.kt: fixed setStartOffsetMs(now - it)')
else:
    print('CustomRpcService.kt: setStartOffsetMs(now - it) not found')

old5 = b'rpc.setEndOffsetMs(it - now)'
new5 = b'rpc.setEndOffsetMs(it)'
cnt5 = content4.count(old5)
if cnt5 > 0:
    content4 = content4.replace(old5, new5, 1)
    with open(path4, 'w') as f:
        f.write(content4)
    print('CustomRpcService.kt: fixed setEndOffsetMs(it - now)')
else:
    print('CustomRpcService.kt: setEndOffsetMs(it - now) not found')

print('Done.')