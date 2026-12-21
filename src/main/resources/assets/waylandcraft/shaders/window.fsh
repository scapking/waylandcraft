#version 330

layout(std140) uniform WindowInfo {
	mat4 transform;
	float alphaBlend;
	// v1.6.4 追加：去色带开关（0.0=关 1.0=开）。放在 alphaBlend 后的 std140 对齐空洞
	// （offset 68），块总大小仍为 96；window.vsh 与 Java WindowInfoUniform 同步。
	float deband;
	vec4 compat;
};

uniform sampler2D Sampler0;

in vec2 texCoord;

out vec4 fragColor;

// v1.6.4 追加：窗口离屏合成去色带（/wl deband）。
// 源缓冲（Chromium/Electron，XRGB8888 8-bit dmabuf）的深色渐变已是 1 级色带台阶，
// 无法无损还原；这里做显示端 deband：
//  1) 13-tap NEAREST 邻域：中心 + 3x3 周围 8 点 + 上下左右 2px 各 1 点
//     （半径 1 的 8 邻域 + 半径 2 十字）。texCoord 为整张 Sampler0 的归一化坐标
//     （bakeSurface 的 UV 直接按 buffer.width/height 归一化，即使 viewport crop
//     仍是整纹理口径），故 px = 1/textureSize(Sampler0, 0) 恰为一源 texel。
//  2) 低对比门槛（含 alpha 逐通道 max-min，阈值 2.5/255 = 8-bit 下最多跨 2 级）：
//     range = max(max(mx.r-mn.r, mx.g-mn.g), max(mx.b-mn.b, mx.a-mn.a))
//     range > 阈值 → 返回中心原值（文字/图标等高对比边缘零改动、不糊不噪）。
//  3) 平滑：avg = (center*4 + sum(12 邻域)) / 16，rgb = mix(center, avg, 1.0)，
//     alpha 保持中心原值（透明语义不变）。
//  4) 之后走既有 compat 光影预补偿链；写 8-bit 目标前对最终 clamp 后 rgb 加稳定
//     像素坐标抖动 ±0.5 LSB（非相干白噪声哈希），把平滑后的分数值正确量化成过渡；
//     整数值像素加 ±0.5 LSB 量化后仍回原值（零副作用），静态内容每帧同值不闪。
// v1.6.6 抖动噪声修正：原 IGN（interleaved gradient noise）是结构化低频周期图案，
// 在曲面/透视/分辨率缩放（默认 1024x648 输出映射到全屏帧缓冲）下与显示像素网格
// 相干干涉，形成随视角漂移的同心环/动态色斑（用户实测 "many rings following my
// viewpoint"）。改为非相干白噪声哈希：无固定空间频率，线性采样缩放后仍呈细颗粒
// 噪声；±0.5 LSB 幅值与全部 deband 语义（13-tap 邻域平滑/阈值/compat/clamp/alpha/
// discard、deband<=0.5 关闭分支原单次采样）保持不变。
// v1.6.7 补充：离屏合成在窗口纹理分辨率上完成，经 LINEAR 重采样+最终 8-bit 量化
// 后这里的纹理级抖动会被抹平 → 色带重新变回硬台阶。因此最终显示分辨率的可见
// deband/dither 移至世界着色器 core/rendertype_window.fsh 的 DEBAND 路径；
// v1.6.9：正常路径（未启用 Iris 光影包）离屏传入 deband=0 保持原始纹理，避免与
// 世界着色器双重平滑/抖动；仅 Iris 光影包启用（世界窗口回退原版管线、无世界
// DEBAND）时本文件离屏路径才承担去色带。off 时仍逐 bit 走原单次采样路径。
// 性能：窗口离屏合成仅在内容更新/tick 更新时执行，13 次 NEAREST 采样成本可忽略。
// 关闭（deband <= 0.5）走原单次 texture(Sampler0, texCoord) 路径，无额外采样、
// 无噪声，与加入本功能前逐 bit 等价（红线）。
const float DEBAND_RANGE_THRESHOLD = 2.5 / 255.0;
const float DEBAND_STRENGTH = 1.0;
const float DEBAND_DITHER_SCALE = 1.0 / 255.0;

vec4 debandSample(vec2 uv, vec2 px) {
	vec4 center = texture(Sampler0, uv);
	vec4 n0 = texture(Sampler0, uv + vec2(-px.x, -px.y));
	vec4 n1 = texture(Sampler0, uv + vec2( 0.0, -px.y));
	vec4 n2 = texture(Sampler0, uv + vec2( px.x, -px.y));
	vec4 n3 = texture(Sampler0, uv + vec2(-px.x,  0.0));
	vec4 n4 = texture(Sampler0, uv + vec2( px.x,  0.0));
	vec4 n5 = texture(Sampler0, uv + vec2(-px.x,  px.y));
	vec4 n6 = texture(Sampler0, uv + vec2( 0.0,  px.y));
	vec4 n7 = texture(Sampler0, uv + vec2( px.x,  px.y));
	vec4 n8 = texture(Sampler0, uv + vec2(-2.0 * px.x, 0.0));
	vec4 n9 = texture(Sampler0, uv + vec2( 2.0 * px.x, 0.0));
	vec4 n10 = texture(Sampler0, uv + vec2(0.0, -2.0 * px.y));
	vec4 n11 = texture(Sampler0, uv + vec2(0.0,  2.0 * px.y));

	vec4 mn = center;
	vec4 mx = center;
	mn = min(mn, n0); mx = max(mx, n0);
	mn = min(mn, n1); mx = max(mx, n1);
	mn = min(mn, n2); mx = max(mx, n2);
	mn = min(mn, n3); mx = max(mx, n3);
	mn = min(mn, n4); mx = max(mx, n4);
	mn = min(mn, n5); mx = max(mx, n5);
	mn = min(mn, n6); mx = max(mx, n6);
	mn = min(mn, n7); mx = max(mx, n7);
	mn = min(mn, n8); mx = max(mx, n8);
	mn = min(mn, n9); mx = max(mx, n9);
	mn = min(mn, n10); mx = max(mx, n10);
	mn = min(mn, n11); mx = max(mx, n11);

	float range = max(max(mx.r - mn.r, mx.g - mn.g), max(mx.b - mn.b, mx.a - mn.a));
	if(range > DEBAND_RANGE_THRESHOLD) {
		return center;
	}

	vec4 avg = (center * 4.0 + n0 + n1 + n2 + n3 + n4 + n5 + n6 + n7 + n8 + n9 + n10 + n11) / 16.0;
	vec4 mixed = mix(center, avg, DEBAND_STRENGTH);
	mixed.a = center.a;
	return mixed;
}

// v1.6.6：稳定、无时间依赖的非相干白噪声哈希（Dave Hoskins 风格 3 维 hash 截取），
// 返回 0..1；同一像素坐标每帧同值（静态内容不闪，不用随机/时间）。
// 不使用 IGN/有序抖动：其结构化低频图案在曲面/透视/缩放重采样下会与像素网格
// 干涉成摩尔纹同心环/动态色斑；哈希白噪声无相干空间频率，线性过滤下只呈细颗粒。
float ditherNoise(vec2 pixel) {
	vec3 p3 = fract(vec3(pixel.xyx) * 0.1031);
	p3 += dot(p3, p3.yzx + 33.33);
	return fract((p3.x + p3.y) * p3.z);
}

void main() {
	vec4 color;
	if(deband > 0.5) {
		vec2 px = 1.0 / vec2(textureSize(Sampler0, 0));
		color = debandSample(texCoord, px);
	} else {
		color = texture(Sampler0, texCoord);
	}
	// v1.4.7 光影兼容（用户反馈"光影模式会干扰窗口的画质可见度"）：
	// Iris 着色器包的 composite 后处理（tonemap 压暗/去饱和/胶片对比）作用在
	// 世界 framebuffer 上，窗口里的应用 UI 因此发灰发暗、可读性下降。
	// 这里做轻度**预补偿**——方向与典型 tonemap 的衰减相反。参数由 Java 侧
	// ShaderCompatPolicy 数据表给出（按光影包名匹配；恒等 (1,1,1,1)=不干预）。
	// 以后要适配新光影包 = 数据表加一行，着色器不动。
	vec3 c = clamp(color.rgb, 0.0, 1.0);
	c = pow(c, vec3(1.0 / max(compat.w, 0.001)));  // 抗压暗
	c *= compat.x;                                  // 亮度
	float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
	c = mix(vec3(l), c, compat.y);                  // 饱和度恢复
	c = vec3(l) + (c - vec3(l)) * compat.z;         // 对比（绕亮度轴，抗灰化）
	color.rgb = clamp(c, 0.0, 1.0);
	// v1.6.4 追加：抖动只作用于最终 8-bit 写入值（clamp 后、写 fragColor 前），
	// 且仅 deband=1 时启用；±0.5 LSB = (noise - 0.5) / 255（v1.6.6 起 noise 为非相干哈希白噪声）。
	if(deband > 0.5) {
		color.rgb += vec3((ditherNoise(gl_FragCoord.xy) - 0.5) * DEBAND_DITHER_SCALE);
	}
	color.a = color.a + alphaBlend * (1 - color.a);
	if(color.a == 0.0) {
		discard;
	}
	fragColor = color;
}
