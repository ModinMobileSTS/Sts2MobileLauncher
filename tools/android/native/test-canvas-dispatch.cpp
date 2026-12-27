// Build the patched Linux Godot template with ccflags=-DSTS2_CANVAS_DISPATCH_HOST.
// c++ -std=c++17 test-canvas-dispatch.cpp -o /tmp/test-canvas-dispatch
// LIBGL_ALWAYS_SOFTWARE=1 xvfb-run -a /tmp/test-canvas-dispatch /path/to/godot
// Use a real GL viewport, not --headless (dummy RenderingServer).
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <iterator>
#include <string>
#include <sys/wait.h>
#include <unistd.h>

namespace {
constexpr const char *scene = R"gd(extends SceneTree

class Painter extends Node2D:
    var events := []
    func _notification(what):
        if what == NOTIFICATION_DRAW:
            events.append("notify")
        elif what == NOTIFICATION_ENTER_TREE:
            events.append("enter")
        elif what == NOTIFICATION_EXIT_TREE:
            events.append("exit")
    func _draw():
        events.append("script")
        draw_rect(Rect2(0, 0, 8, 8), Color.BLUE)

var failed := false
var events := []
var leaf := Node2D.new()
var view := SubViewport.new()

func check(condition, label):
    if not condition:
        printerr("FAILED: ", label)
        failed = true

func pixel(x, color):
    var actual := view.get_texture().get_image().get_pixel(x, 4)
    check(actual.a == 0 if color.a == 0 else actual.is_equal_approx(color), [x, color, actual])

func mark(label):
    events.append(label)

func paint():
    events.append("draw")
    leaf.draw_rect(Rect2(0, 0, 8, 8), Color.RED)

func layer(z: int, color: Color) -> ColorRect:
    var patch := ColorRect.new()
    patch.size = Vector2(8, 8)
    patch.position.x = 40
    patch.color = color
    patch.z_index = z
    view.add_child(patch)
    return patch

func check_z_order():
    # Visit in neither Z nor reverse Z order. Include the last partial
    # word, both ends of the signed range and a tie across two frames.
    var top := layer(4096, Color.RED)
    var low := layer(-4096, Color.BLUE)
    var left := layer(-1, Color.BLACK)
    var right := layer(0, Color.WHITE)
    var last := layer(0, Color.GREEN)
    await RenderingServer.frame_post_draw
    pixel(44, Color.RED)
    top.free()
    await RenderingServer.frame_post_draw
    pixel(44, Color.GREEN)
    view.move_child(right, -1)
    await RenderingServer.frame_post_draw
    pixel(44, Color.WHITE)
    right.visible = false
    last.z_index = -64
    await RenderingServer.frame_post_draw
    pixel(44, Color.BLACK)
    left.free()
    last.free()
    await RenderingServer.frame_post_draw
    pixel(44, Color.BLUE)
    low.free()
    right.free()
    await RenderingServer.frame_post_draw
    pixel(44, Color.TRANSPARENT)

func _initialize():
    run.call_deferred()

func run():
    if "on" in OS.get_cmdline_user_args():
        Engine.call("_sts2_reduce_art_textures")
    view.size = Vector2i(48, 16)
    view.transparent_bg = true
    view.render_target_update_mode = SubViewport.UPDATE_ALWAYS
    root.add_child(view)
    view.add_child(leaf)
    leaf.add_to_group("bare")
    await RenderingServer.frame_post_draw
    await RenderingServer.frame_post_draw
    pixel(4, Color.TRANSPARENT)
    check(leaf.global_transform == Transform2D.IDENTITY, "initial transform")
    await process_frame
    leaf.call_deferred("queue_redraw")
    leaf.call_deferred("queue_redraw")
    notify_group_flags(GROUP_CALL_DEFERRED, "bare", CanvasItem.NOTIFICATION_DRAW)
    notify_group_flags(GROUP_CALL_DEFERRED, "bare", CanvasItem.NOTIFICATION_DRAW)
    await RenderingServer.frame_post_draw
    RenderingServer.canvas_item_add_rect(leaf.get_canvas_item(), Rect2(0, 0, 8, 8), Color.GREEN)
    await RenderingServer.frame_post_draw
    pixel(4, Color.GREEN)
    leaf.queue_redraw()
    await RenderingServer.frame_post_draw
    pixel(4, Color.TRANSPARENT)

    # Resolve observers at delivery; preserve the first callback's queue position.
    mark.call_deferred("before")
    leaf.queue_redraw()
    leaf.queue_redraw()
    leaf.draw.connect(paint)
    mark.call_deferred("between")
    leaf.call_deferred("queue_redraw")
    mark.call_deferred("after")
    await RenderingServer.frame_post_draw
    check(events == ["before", "draw", "between", "after", "draw"], events)
    pixel(4, Color.RED)
    var shader := Shader.new()
    shader.code = "shader_type canvas_item; render_mode unshaded; void fragment() { COLOR = vec4(0., 1., 0., 1.); }"
    var material := ShaderMaterial.new()
    material.shader = shader
    leaf.material = material
    await RenderingServer.frame_post_draw
    pixel(4, Color.GREEN)
    leaf.material = null
    await RenderingServer.frame_post_draw
    pixel(4, Color.RED)
    leaf.draw.disconnect(paint)
    leaf.queue_redraw()
    await RenderingServer.frame_post_draw
    pixel(4, Color.TRANSPARENT)

    # A clean empty leaf becomes a parent. Keep script notifications, signals,
    # lifecycle and per-object deferred ordering, even for identical DRAW IDs.
    var child := Painter.new()
    child.draw.connect(func(): child.events.append("signal"))
    leaf.add_child(child)
    child.add_to_group("scripted")
    await RenderingServer.frame_post_draw
    check(child.events == ["enter", "notify", "signal", "script"], child.events)
    pixel(4, Color.BLUE)
    child.events.clear()
    notify_group_flags(GROUP_CALL_DEFERRED, "scripted", CanvasItem.NOTIFICATION_DRAW)
    notify_group_flags(GROUP_CALL_DEFERRED, "scripted", CanvasItem.NOTIFICATION_DRAW)
    child.queue_redraw()
    child.queue_redraw()
    leaf.position.x = 16
    await RenderingServer.frame_post_draw
    check(child.events == ["notify", "notify", "notify", "signal", "script"], child.events)
    pixel(4, Color.TRANSPARENT)
    pixel(20, Color.BLUE)
    leaf.hide()
    await RenderingServer.frame_post_draw
    pixel(20, Color.TRANSPARENT)
    leaf.show()
    await RenderingServer.frame_post_draw
    pixel(20, Color.BLUE)
    child.events.clear()
    leaf.remove_child(child)
    leaf.add_child(child)
    await RenderingServer.frame_post_draw
    check(child.events == ["exit", "enter", "notify", "signal", "script"], child.events)
    pixel(20, Color.BLUE)
    child.free()
    await RenderingServer.frame_post_draw
    pixel(20, Color.TRANSPARENT)

    # The object gains a script after enqueue. Both notifications must arrive.
    var changed := Node2D.new()
    view.add_child(changed)
    changed.add_to_group("late_script")
    await RenderingServer.frame_post_draw
    notify_group_flags(GROUP_CALL_DEFERRED, "late_script", CanvasItem.NOTIFICATION_DRAW)
    notify_group_flags(GROUP_CALL_DEFERRED, "late_script", CanvasItem.NOTIFICATION_DRAW)
    changed.set_script(Painter)
    changed.get("events").clear()
    await RenderingServer.frame_post_draw
    check(changed.get("events") == ["notify", "notify"], changed.get("events"))
    changed.free()

    # No draw commands, but an observable visibility notifier.
    var notifier := VisibleOnScreenNotifier2D.new()
    notifier.rect = Rect2(0, 0, 8, 8)
    notifier.screen_entered.connect(mark.bind("in"))
    notifier.screen_exited.connect(mark.bind("out"))
    events.clear()
    view.add_child(notifier)
    for i in 3:
        await RenderingServer.frame_post_draw
    notifier.position.x = 100
    for i in 3:
        await RenderingServer.frame_post_draw
    check(events == ["in", "out"], events)
    await check_z_order()
    if not failed:
        print("Canvas dispatch API and pixels passed")
    quit(1 if failed else 0)
)gd";

bool run(const char *host, const std::filesystem::path &project, bool enabled) {
    const auto log = project / "run.log";
    const pid_t pid = fork();
    if (pid < 0) return false;
    if (!pid) {
        if (!freopen(log.c_str(), "w", stdout) || dup2(STDOUT_FILENO, STDERR_FILENO) < 0) _exit(126);
        execl(host, host, "--path", project.c_str(), "--rendering-method", "gl_compatibility",
                "--quit-after", "120", "--script", "res://dispatch.gd", "--", enabled ? "on" : "off", nullptr);
        _exit(127);
    }
    int status;
    if (waitpid(pid, &status, 0) != pid) return false;
    std::ifstream input(log);
    const std::string text(std::istreambuf_iterator<char>{input}, {});
    std::cout << text;
    if (!WIFEXITED(status) || WEXITSTATUS(status) || text.find("Canvas dispatch API and pixels passed") == std::string::npos ||
            text.find("ERROR:") != std::string::npos) return false;
    for (const char *marker : {"empty cull", "empty redraw", "adjacent redraw", "adjacent draw"}) {
        if ((text.find(std::string("STS2 dispatch: ") + marker) != std::string::npos) != enabled) {
            std::cerr << "Unexpected dispatch coverage: " << marker << '\n';
            return false;
        }
    }
    return true;
}
} // namespace

int main(int argc, char **argv) {
    if (argc != 2 || access(argv[1], X_OK) != 0) {
        std::cerr << "usage: test-canvas-dispatch PATCHED_GODOT_HOST\n";
        return 2;
    }
    char dir[] = "/tmp/sts2-canvas-dispatch-XXXXXX";
    if (!mkdtemp(dir)) return 2;
    const std::filesystem::path project(dir);
    std::filesystem::create_directory(project / ".godot");
    std::ofstream(project / ".godot/global_script_class_cache.cfg") << "list=[]\n";
    std::ofstream(project / "project.godot") << "config_version=5\n[application]\nconfig/name=\"Canvas Dispatch\"\n"
            "[display]\nwindow/size/viewport_width=64\nwindow/size/viewport_height=64\n"
            "[rendering]\nrenderer/rendering_method=\"gl_compatibility\"\n";
    std::ofstream(project / "dispatch.gd") << scene;
    const bool ok = run(argv[1], project, false) && run(argv[1], project, true);
    std::filesystem::remove_all(project);
    return ok ? 0 : 1;
}
