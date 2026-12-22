# Run a patched Android template with --script res://test-noise-jobs.gd.
# No original assets or .NET assembly needed. Assertions must work in release.
extends SceneTree

# A scripted generator must stay on the caller. It also provides the synchronous
# reference for the real image pipeline (including gradient and mip bytes).
class ReferenceNoise extends FastNoiseLite:
	func _init() -> void:
		seed = 31

var texture: NoiseTexture2D
var reference: NoiseTexture2D
var abandoned: NoiseTexture2D
var initial_rid: RID
var phase := 0
var large: NoiseTexture2D
var simultaneous: NoiseTexture2D
var last_publication := -1

func _initialize() -> void:
	create_timer(15.0).timeout.connect(_fail.bind("no final image"))
	_begin.call_deferred()

func _begin() -> void:
	var ramp := Gradient.new()
	ramp.interpolation_mode = Gradient.GRADIENT_INTERPOLATE_CUBIC
	ramp.interpolation_color_space = Gradient.GRADIENT_COLOR_SPACE_OKLAB
	ramp.add_point(0.4, Color(0.15, 0.2, 0.9, 0.25))
	texture = NoiseTexture2D.new()
	texture.noise = FastNoiseLite.new()
	reference = NoiseTexture2D.new()
	reference.noise = ReferenceNoise.new()
	for item in [texture, reference]:
		item.width = 31
		item.height = 17
		item.color_ramp = ramp
		item.seamless = true
		item.seamless_blend_skirt = 0.293
		item.noise.domain_warp_enabled = true
		item.noise.offset = Vector3(11, -12, 13)
		item.in_3d_space = true
		item.normalize = false
	initial_rid = texture.get_rid()
	texture.changed.connect(_published)
	abandoned = NoiseTexture2D.new()
	abandoned.width = 32
	abandoned.height = 32
	abandoned.noise = texture.noise
	abandoned.changed.connect(_fail.bind("published an abandoned image"))
	# The constructor's deferred update has run, but the idle collector cannot
	# have run yet, even if the worker completed immediately.
	_invalidate.call_deferred()

func _invalidate() -> void:
	if texture.get_image() != null or reference.get_image() == null:
		_fail("native and scripted first-generation scheduling diverged from contract")
		return
	var weak: WeakRef = weakref(abandoned)
	abandoned = null
	if weak.get_ref() != null:
		_fail("the worker pinned the texture")
		return
	phase = 1
	var source := texture.noise as FastNoiseLite
	source.seed = 31
	texture.color_ramp.set_color(1, Color(0.2, 0.8, 0.35, 0.5))
	for item in [texture, reference]:
		item.width = 43
		item.width = 29
		item.invert = true

func _published() -> void:
	if OS.get_thread_caller_id() != OS.get_main_thread_id() or texture.get_rid() != initial_rid:
		_fail("wrong publication thread or replaced consumer RID")
		return
	if phase < 1 or phase > 2 or texture.get_image() == null or texture.get_image().get_data() != reference.get_image().get_data():
		_fail("unexpected, stale or non-identical noise image, phase %d" % phase)
		return
	if phase == 1:
		# Invalidate reentrantly while the previous changed signal is on stack.
		phase = 2
		for item in [texture, reference]:
			item.color_ramp = null
			item.seamless = false
			item.in_3d_space = false
			item.normalize = true
			item.as_normal_map = true
			item.bump_strength = 2.5
			item.generate_mipmaps = false
		return
	phase = 3
	# Match the 512x512 seamless room workload. Both requests must return
	# from the message queue before either image is published.
	large = NoiseTexture2D.new()
	simultaneous = NoiseTexture2D.new()
	for item in [large, simultaneous]:
		item.noise = FastNoiseLite.new()
		item.seamless = true
		item.seamless_blend_skirt = 0.293
		item.changed.connect(_large_ready)
	_after_requests.call_deferred()

func _after_requests() -> void:
	if large.get_image() != null or simultaneous.get_image() != null:
		_fail("room noise generated synchronously")
		return
	phase = 4

func _large_ready() -> void:
	if phase != 4 or OS.get_thread_caller_id() != OS.get_main_thread_id():
		_fail("room publication before the deferred barrier or outside the main thread")
		return
	if last_publication == Engine.get_process_frames():
		_fail("multiple room textures published in the same idle frame")
		return
	last_publication = Engine.get_process_frames()
	if large.get_image() == null or simultaneous.get_image() == null:
		return
	if large.get_image().get_size() != Vector2i(512, 512) or large.get_image().get_data() != simultaneous.get_image().get_data():
		_fail("room noise mismatch")
		return
	print("NoiseTexture2D async image parity, lifetime and room uploads: PASS")
	quit(0)

func _fail(reason: String) -> void:
	push_error(reason)
	quit(1)
