#version 330

uniform sampler2D Sampler0;

in vec2 texCoord0;

out vec4 fragColor;

#ifdef DEBAND
#ifndef NO_COLOR
// v1.6.9：最终显示（世界）分辨率去色带/抖动（/wl deband）。
// 背景与演进：
//  - v1.6.7 把可见的 deband/dither 从离屏 window.fsh 移到世界着色器（按最终屏幕
//    像素执行），但旧实现按 SOURCE 纹理 texel（textureSize）取 13-tap 邻域，且
//    抖动仅 ±0.5 LSB：屏幕缩放/透视/曲面下邻域半径与屏幕像素不一致，纯 8-bit
//    平台上的整数级差经 ±0.5 LSB 量化仍回到原整数（平台不变），部分窗口仍出现
//    硬色环/动态色斑/摩尔纹。
//  - v1.6.9：
//  1) 邻域取样改按 **屏幕空间导数** dFdx/dFdy 步进：中心 + 3x3 屏幕像素邻域
//     (±dx/±dy/±dx±dy) + 上下左右 ±2 屏幕像素十字（共 13-tap），与窗口缩放/
//     曲面/透视/输出分辨率无关；Sampler0 为 LINEAR/CLAMP_TO_EDGE，
//     textureLod(...,0.0) 在该无 mip 纹理上等价 LINEAR 采样，且避免非一致
//     控制流中的隐式导数/无用 LOD 计算。
//  2) 低对比门槛：邻域逐通道（含 alpha）max-min ≤ 2.5/255（8-bit 最多跨 2 级）。
//     文字/图标等 > 2.5/255 的高对比邻域不参与平滑与抖动。
//  3) 低对比 → 加权平均 avg=(center*4 + 12 邻域)/16，alpha 保持中心原值（透明
//     语义不变），并跳过 RGSS；返回 range 供抖动门控。
//  4) 高对比 → 不使用平滑/噪声；RGSS 定义时走原 4-tap 旋转网格采样，否则回退
//     到 center 采样（保持旧抗锯齿语义）。
//  5) 抖动仅在低对比且 **邻域存在色差/台阶（range > 0）** 时启用（纯平 UI 背景
//     range==0 不加噪，避免整片暗色背景出现 ±1 级颗粒）；幅度改为 **TPDF 三角
//     分布 ±1 LSB**：两路独立屏幕像素白噪声哈希之和减 1（峰值 ±1 LSB，无偏、
//     零均值），在 clamp 后的 RGB 上量化即可打破整数平台/硬色环；白噪声无相干
//     空间频率，曲面/透视/缩放不会形成摩尔纹同心环（不使用 IGN 等结构化噪声）。
//     抖动在屏幕坐标 gl_FragCoord.xy 上静态求值（无时间 uniform，不闪）。
// 开销：低对比背景区 13 次显式 LOD 纹理采样（无 RGSS）；高对比边缘 13 + 4
// 次，但高对比区域通常只占少量像素。GT 730M 级别 GPU 可承受。
const float DEBAND_RANGE_THRESHOLD = 2.5 / 255.0;
const float DEBAND_DITHER_SCALE = 1.0 / 255.0;

vec4 debandSample(vec2 uv, vec2 dx, vec2 dy, out bool smoothed, out float rangeOut) {
	vec4 center = textureLod(Sampler0, uv, 0.0);
	vec4 n0 = textureLod(Sampler0, uv - dx - dy, 0.0);
	vec4 n1 = textureLod(Sampler0, uv - dy, 0.0);
	vec4 n2 = textureLod(Sampler0, uv + dx - dy, 0.0);
	vec4 n3 = textureLod(Sampler0, uv - dx, 0.0);
	vec4 n4 = textureLod(Sampler0, uv + dx, 0.0);
	vec4 n5 = textureLod(Sampler0, uv - dx + dy, 0.0);
	vec4 n6 = textureLod(Sampler0, uv + dy, 0.0);
	vec4 n7 = textureLod(Sampler0, uv + dx + dy, 0.0);
	vec4 n8 = textureLod(Sampler0, uv - 2.0 * dx, 0.0);
	vec4 n9 = textureLod(Sampler0, uv + 2.0 * dx, 0.0);
	vec4 n10 = textureLod(Sampler0, uv - 2.0 * dy, 0.0);
	vec4 n11 = textureLod(Sampler0, uv + 2.0 * dy, 0.0);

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
	rangeOut = range;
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
	// 导数在一致控制流（分支前）求值：既用于屏幕空间 13-tap 邻域，也用于高对比 RGSS。
	vec2 dx = dFdx(texCoord0);
	vec2 dy = dFdy(texCoord0);
	bool smoothed = false;
	float range = 0.0;
	color = debandSample(texCoord0, dx, dy, smoothed, range);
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
	// 仅低对比且有台阶（range>0）才抖动：纯平背景（range==0）无噪点；TPDF ±1 LSB。
	if(smoothed && range > 0.0) {
		color.rgb = clamp(color.rgb, 0.0, 1.0);
		float n1 = ditherNoise(gl_FragCoord.xy);
		float n2 = ditherNoise(gl_FragCoord.xy + vec2(17.0, 31.0));
		color.rgb += vec3(((n1 + n2) - 1.0) * DEBAND_DITHER_SCALE);
	}
#endif
#endif
	fragColor = color;
}
