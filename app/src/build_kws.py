"""Compile the small JNI bridge against pinned official sherpa-onnx binaries."""
from pathlib import Path
import hashlib
import os
import json
import shutil
import subprocess
from build_config import ROOT, SDK

MODEL = 'sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile'

def main():
    vendor=ROOT/'vendor'; out=ROOT/'android/build/kws'; out.mkdir(parents=True,exist_ok=True)
    lib=ROOT/'android/build/runtime/install/lib'
    prebuilt=SDK/'ndk'/os.environ.get('NDK_VERSION','28.2.13676358')/'toolchains/llvm/prebuilt'
    toolchain=next(iter(sorted(prebuilt.iterdir())))
    subprocess.run([str(toolchain/'bin/armv7a-linux-androideabi27-clang++'),
        '-std=c++17','-shared','-fPIC','-O2',str(ROOT/'android/kws_bridge.cpp'),
        '-I'+str(vendor),'-L'+str(lib),'-lsherpa-onnx-c-api',
        '-Wl,-rpath,$ORIGIN','-Wl,-z,max-page-size=16384',
        # Android 8 process shutdown must not unload dependency TLS finalizers early.
        '-Wl,-z,nodelete',
        '-o',str(out/'liblx04-kws.so')],check=True)
    shutil.copy2(lib/'libsherpa-onnx-c-api.so',out/'libsherpa-onnx-c-api.so')
    shutil.copy2(vendor/'jniLibs/armeabi-v7a/libonnxruntime.so',out/'libonnxruntime.so')
    shutil.copy2(toolchain/'sysroot/usr/lib/arm-linux-androideabi/libc++_shared.so',out/'libc++_shared.so')
    for path in out.glob('*.so'):
        subprocess.run([str(toolchain/'bin/llvm-strip'),'--strip-unneeded',str(path)],check=True)
    model=out/'model';model.mkdir(exist_ok=True)
    for name in ('encoder-epoch-12-avg-2-chunk-16-left-64.onnx',
                 'decoder-epoch-12-avg-2-chunk-16-left-64.onnx',
                 'joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx','tokens.txt'):
        shutil.copy2(vendor/MODEL/name,model/name)
    # 【2026-12-09 最终】主唤醒词改为两字「豆包」(4 token)：只对齐前两个音节，
    # 连读/儿化尾音不再参与强制对齐。离线 13 正 / 23 负：四字词 8/13、0 误报；
    # 两字 :2.5 #0.20 为 11/13、1 误报，救回快读连读与「豆包儿」；加副关键词反而掉召回。
    # 原四字喊法完全兼容。':score'/'#threshold' 是官方合法语法；
    # 此前判「旧格式无效」是离线脚本把 get_result() 当对象造成的假阴性。
    # 采集前端固定 ×12 硬钳位已在 WakeEndpoint 改为 RMS AGC。
    # 【2026-12-09 三种切换共存】主 wake.txt 两条音素完全不同的词共存：
    #   run/kws_dual_keyword_test.py 实测主词 11/13 召回、1 误报完全不变，切换词 7/7。
    #   命中后由 model_switch/wake.txt 判别器回看历史音频决定进对话 or 切换。
    # 【2026-12-11 唤醒词可配置】这里写的是「默认词表」，只作为 assets 初值。
    #   用户在 APP 里选的唤醒词由 screen/WakeWords.java 写到 files/model/wake.txt
    #   （VoiceService 启动时用 WakeWords.apply() 覆盖 assets 拷贝），
    #   候选词表与阈值必须与 WakeWords.CHOICES 保持一致 —— 改这里也要改那里。
    #   离线实测（run/kws_ship_config_test.py，出货配置 = 候选词 + 回到小爱）：
    #   豆包 3/4（+60% 语速漏）、豆包豆包/你好小豆/豆包同学/小豆小豆/小豆同学 全 4/4，
    #   切换词 7/7、误报 0/17。六词同挂会让「豆包豆包」「豆包同学」掉到 0/4
    #   （与「豆包」共享 d òu b āo 前缀、互相抢 beam），所以一次只挂一个候选词。
    (model/'wake.txt').write_text(
        'n ǐ h ǎo d òu b āo :3.0 #0.15 @你好豆包\n'
        'h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n', encoding='utf-8')
    # 判别器词表：VoiceService 运行时写成 model_switch/wake.txt，
    # 只在主引擎命中后一次性回看历史，不参与流式 feed，也不塞进主 wake.txt。
    # 【2026-12-09】run/kws_discriminator_test.py：规范 7 种说法 7/7，加两条变体后
    # 总召回 7/10 -> 9/10，误报 0/16；两档阈值别名是官方合法语法。
    # 必须与 VoiceService 常量一致；此文件仅作源码记录。
    (model/'wake_switch.txt').write_text(
        'h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n'
        'h uí d ào x iǎo ài :3.0 #0.04 @回到小爱松\n'
        'h uí x iǎo ài :2.5 #0.20 @回小爱\n'
        'q iē d ào x iǎo ài :2.5 #0.20 @切到小爱\n', encoding='utf-8')
    report={'runtime':'k2-fsa/sherpa-onnx v1.13.5','model':MODEL,
            'files':{str(p.relative_to(out)):hashlib.sha256(p.read_bytes()).hexdigest()
                     for p in out.rglob('*') if p.is_file() and p.name!='manifest.json'}}
    (out/'manifest.json').write_text(json.dumps(report,indent=2)+'\n')
    print('Built ARMv7 offline KWS bridge and model bundle.')

if __name__=='__main__':main()
