// 核心：事件、模块、设置、网易云接口、播放器、一起听歌。不碰任何绘图。
dependencies {
    "implementation"("org.jcraft:jorbis:0.0.17")     // Ogg Vorbis 解码
    "implementation"("javazoom:jlayer:1.0.1")       // MP3 解码
    "implementation"("com.google.zxing:core:3.3.3") // 登录二维码

    // 测试专用依赖，不会打进任何 mod jar
    "testImplementation"("junit:junit:4.13.2")
    "testImplementation"("com.google.code.gson:gson:2.2.4")
    "testImplementation"("org.apache.logging.log4j:log4j-api:2.0-beta9")
}
