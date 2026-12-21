#version 330

uniform sampler2D Sampler0;

in vec2 texCoord0;

out vec4 fragColor;

#ifdef DEBAND
#ifndef NO_COLOR
// v1.6.7：最终显示（世界）分辨率去色带/抖动（/wl deband）。
// 背景：离屏 window.fsh 的 deband 在窗口纹理分辨率上完成；默认 1024x648 窗口
// 纹理经 LINEAR 重采样放大到最终帧缓冲并在 8-bit 目标重新量化后，纹理里的
// 低幅抖动被抹平，色带重新退化成干净 1-px 台阶（用户实测"摩尔纹还在"）。
// 这里把 deband 移到世界着色器、按最终屏幕像素执行：
//  1) 邻域取样：中心 + 3x3 8 邻域 + 上下左右 ±2 texel 十字（13-tap，半径按
//     textureSize(Sampler0,0) 换算 texel）；Sampler0 为 LINEAR/CLAMP_TO_EDGE，
//     textureLod(...,0.0) 在该无 mip 纹理上等价 LINEAR 采样，且避免非一致
//     控制流中的隐式导数/无用 LOD 计算。
//  2) 低对比门槛：邻域逐通道（含 alpha）max-min ≤ 2.5/255（8-bit 最多跨 2 级）。
//     文字/图标等 > 2.5/255 的高对比邻域不参与平滑与抖动。
//  3) 低对比 → 加权平均 avg=(center*4 + 12 邻域)/16，alpha 保持中心原值（透明
//     语义不变），并跳过 RGSS（省掉 4-tap 叠加开销）。
//  4) 高对比 → 不使用平滑/噪声；RGSS 定义时走原 4-tap 旋转网格采样，否则回退
//     到 center 采样（保持旧抗锯齿语义）。
//  5) 仅低对比路径在最终写入前加屏幕像素坐标（gl_FragCoord.xy）非相干白噪声
//     抖动 ±0.5 LSB：在最终 8-bit 目标上直接量化出亚像素过渡；白噪声无相干
//     空间频率，曲面/透视/缩放不会形成摩尔纹同心环。不使用 IGN 等结构化低频
//     噪声（v1.6.6 已实测会在曲面/缩放下产生动态色斑）。
// 开销：低对比背景区 13 次显式 LOD 纹理采样（无 RGSS）；高对比边缘 13 + 4
// 次，但高对比区域通常只占少量像素。GT 730M 级别 GPU 可承受。
const float DEBAND_RANGE_THRESHOLD = 2.5 / 255.0;
const float DEBAND_DITHER_SCALE = 1.0 / 255.0;

vec4 debandSample(vec2 uv, vec2 px, out bool smoothed) {
	vec4 center = textureLod(Sampler0, uv, 0.0);
	vec4 n0 = textureLod(Sampler0, uv + vec2(-px.x, -px.y), 0.0);
	vec4 n1 = textureLod(Sampler0, uv + vec2( 0.0, -px.y), 0.0);
	vec4 n2 = textureLod(Sampler0, uv + vec2( px.x, -px.y), 0.0);
	vec4 n3 = textureLod(Sampler0, uv + vec2(-px.x,  0.0), 0.0);
	vec4 n4 = textureLod(Sampler0, uv + vec2( px.x,  0.0), 0.0);
	vec4 n5 = textureLod(Sampler0, uv + vec2(-px.x,  px.y), 0.0);
	vec4 n6 = textureLod(Sampler0, uv + vec2( 0.0,  px.y), 0.0);
	vec4 n7 = textureLod(Sampler0, uv + vec2( px.x,  px.y), 0.0);
	vec4 n8 = textureLod(Sampler0, uv + vec2(-2.0 * px.x, 0.0), 0.0);
	vec4 n9 = textureLod(Sampler0, uv + vec2( 2.0 * px.x, 0.0), 0.0);
	vec4 n10 = textureLod(Sampler0, uv + vec2(0.0, -2.0 * px.y), 0.0);
	vec4 n11 = textureLod(Sampler0, uv + vec2(0.0,  2.0 * px.y), 0.0);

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
		smoothed = false;
		return center;
	}

	vec4 avg = (center * 4.0 + n0 + n1 + n2 + n3 + n4 + n5 + n6 + n7 + n8 + n9 + n10 + n11) / 16.0;
	smoothed = true;
	avg.a = center.a;
	return avg;
}

// 非相干白噪声哈希（Dave Hoskins hash13 截取），同 window.fsh：同一屏幕像素
// 坐标每帧同值（静态不闪），无时间 uniform，无结构化低频图案。
float ditherNoise(vec2 pixel) {
	vec3 p3 = fract(vec3(pixel.xyx) * 0.1031);
	p3 += dot(p3, p3.yzx + 33.33);
	return fract((p3.x + p3.y) * p3.z);
}
#endif
#endif

void main() {
	vec4 color;
#ifdef DEBAND
#ifndef NO_COLOR
#ifdef RGSS
	vec2 dx = dFdx(texCoord0);
	vec2 dy = dFdy(texCoord0);
#endif
	vec2 px = 1.0 / vec2(textureSize(Sampler0, 0));
	bool smoothed = false;
	color = debandSample(texCoord0, px, smoothed);
	if(!smoothed) {
#ifdef RGSS
		vec4 c1 = textureLod(Sampler0, texCoord0 + dx * -0.125 + dy * -0.375, 0.0);
		vec4 c2 = textureLod(Sampler0, texCoord0 + dx *  0.375 + dy * -0.125, 0.0);
		vec4 c3 = textureLod(Sampler0, texCoord0 + dx * -0.375 + dy *  0.125, 0.0);
		vec4 c4 = textureLod(Sampler0, texCoord0 + dx *  0.125 + dy *  0.375, 0.0);
		color = (c1 + c2 + c3 + c4) * 0.25;
#endif
	}
#else
	color = texture(Sampler0, texCoord0);
#endif
#else
#ifdef RGSS
	// Rotated Grid Super Sampling Anti-Aliasing（DEBAND 未定义：v1.6.6 前原路径）
	vec2 dx = dFdx(texCoord0);
	vec2 dy = dFdy(texCoord0);

	vec4 c1 = texture(Sampler0, texCoord0 + dx * -0.125 + dy * -0.375);
	vec4 c2 = texture(Sampler0, texCoord0 + dx *  0.375 + dy * -0.125);
	vec4 c3 = texture(Sampler0, texCoord0 + dx * -0.375 + dy *  0.125);
	vec4 c4 = texture(Sampler0, texCoord0 + dx *  0.125 + dy *  0.375);
	color = (c1 + c2 + c3 + c4) * 0.25;
#else
	color = texture(Sampler0, texCoord0);
#endif
#endif

#ifdef ALPHA_CUTOUT
	if(color.a < 0.6) {
#else
	if(color.a < 0.001) {
#endif
		discard;
	}

#ifdef ALPHA_CUTOUT
	color.a = 1.0;
#endif
#ifdef NO_COLOR
	color = vec4(vec3(0.0), color.a);
#endif
#ifdef DEBAND
#ifndef NO_COLOR
	if(smoothed) {
		color.rgb += vec3((ditherNoise(gl_FragCoord.xy) - 0.5) * DEBAND_DITHER_SCALE);
	}
#endif
#endif
	fragColor = color;
}
