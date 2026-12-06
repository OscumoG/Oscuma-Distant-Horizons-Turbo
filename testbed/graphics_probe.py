#!/usr/bin/env python3
"""Create Minecraft 26.3's SDL3/OpenGL context using its original native library."""
import argparse
import ctypes
import ctypes.util
import json
import os
import pathlib
import tempfile
import zipfile


def probe(mc_main_dir):
    report = {"video_driver": os.environ.get("SDL_VIDEO_DRIVER"),
              "force_egl": os.environ.get("SDL_VIDEO_FORCE_EGL"),
              "requested_opengl": "3.3 core, forward-compatible, sRGB",
              "passed": False}
    natives = sorted(mc_main_dir.glob("libraries/org/lwjgl/lwjgl-sdl/*/*-natives-linux.jar"))
    if len(natives) != 1:
        raise ValueError(f"Expected one original SDL3 native JAR, found {len(natives)}")
    with tempfile.TemporaryDirectory(prefix="oscuma-sdl-probe-") as directory:
        with zipfile.ZipFile(natives[0]) as jar:
            members = [name for name in jar.namelist() if name.endswith("/libSDL3.so")]
            if len(members) != 1:
                raise ValueError("Original native JAR has an ambiguous SDL3 library")
            native = pathlib.Path(directory) / "libSDL3.so"
            native.write_bytes(jar.read(members[0]))
        sdl = ctypes.CDLL(str(native))
        def function(name, restype, *argtypes):
            call = getattr(sdl, name)
            call.restype, call.argtypes = restype, list(argtypes)
            return call
        boolean, integer, pointer = ctypes.c_bool, ctypes.c_int, ctypes.c_void_p
        error = function("SDL_GetError", ctypes.c_char_p)
        init = function("SDL_Init", boolean, ctypes.c_uint32)
        quit_sdl = function("SDL_Quit", None)
        load_gl = function("SDL_GL_LoadLibrary", boolean, ctypes.c_char_p)
        set_attribute = function("SDL_GL_SetAttribute", boolean, integer, integer)
        get_attribute = function("SDL_GL_GetAttribute", boolean, integer, ctypes.POINTER(integer))
        create_window = function("SDL_CreateWindow", pointer, ctypes.c_char_p, integer, integer, ctypes.c_uint64)
        destroy_window = function("SDL_DestroyWindow", None, pointer)
        create_context = function("SDL_GL_CreateContext", pointer, pointer)
        destroy_context = function("SDL_GL_DestroyContext", boolean, pointer)
        make_current = function("SDL_GL_MakeCurrent", boolean, pointer, pointer)
        get_proc = function("SDL_GL_GetProcAddress", pointer, ctypes.c_char_p)
        def require(result, operation):
            if not result:
                raise RuntimeError(f"{operation}: {(error() or b'<no SDL error>').decode(errors='replace')}")
        window, context = None, None
        try:
            function("SDL_SetMainReady", None)()
            require(init(0x20), "SDL_Init video")
            report["sdl_version"] = function("SDL_GetVersion", integer)()
            gl_name = ctypes.util.find_library("GL")
            if not gl_name:
                raise RuntimeError("OpenGL loader libGL is unavailable")
            gl = ctypes.CDLL(gl_name, mode=ctypes.RTLD_GLOBAL)
            require(load_gl(gl_name.encode()), "SDL_GL_LoadLibrary(libGL)")
            # LWJGL GL$1 resolves via glXGetProcAddress first, then dlsym only as fallback.
            # libGL's exported dispatch trampoline is not necessarily the same pointer.
            glx_get_proc = gl.glXGetProcAddress
            glx_get_proc.restype, glx_get_proc.argtypes = pointer, [ctypes.c_char_p]
            lwjgl_error = glx_get_proc(b"glGetError") or ctypes.cast(gl.glGetError, pointer).value
            report["gl_get_error_identity"] = lwjgl_error == get_proc(b"glGetError")
            if not report["gl_get_error_identity"]:
                raise RuntimeError("RenderPearl glGetError identity check would fail")
            # Exact attributes and utility-window flags from the original GlBackend/GlDevice.
            for attribute, value in ((17, 3), (18, 3), (20, 1), (19, 2), (22, 1)):
                require(set_attribute(attribute, value), f"SDL_GL_SetAttribute({attribute})")
            window = create_window(b"Oscuma original SDL3 graphics probe", 320, 480, 2147614730)
            require(window, "SDL_CreateWindow")
            context = create_context(window)
            require(context, "SDL_GL_CreateContext")
            require(make_current(window, context), "SDL_GL_MakeCurrent")
            for name, attribute in (("context_major", 17), ("context_minor", 18), ("srgb_capable", 22)):
                value = integer()
                require(get_attribute(attribute, ctypes.byref(value)), f"SDL_GL_GetAttribute({attribute})")
                report[name] = value.value
            get_string = ctypes.CFUNCTYPE(ctypes.c_char_p, ctypes.c_uint)(get_proc(b"glGetString"))
            for name, attribute in (("vendor", 0x1F00), ("renderer", 0x1F01), ("opengl_version", 0x1F02)):
                report[name] = (get_string(attribute) or b"").decode(errors="replace")
            if (report["context_major"], report["context_minor"]) < (3, 3) or report["srgb_capable"] != 1:
                raise RuntimeError("Created context does not satisfy Minecraft's 3.3/sRGB requirements")
            report["passed"] = True
        except Exception as failure:
            report["error"] = str(failure)
        finally:
            if context:
                destroy_context(context)
            if window:
                destroy_window(window)
            quit_sdl()
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mc-main-dir", type=pathlib.Path, required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    try:
        report = probe(args.mc_main_dir)
    except Exception as failure:
        report = dict(passed=False, error=str(failure))
    rendered = json.dumps(report, sort_keys=True)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(rendered + "\n")
    print(rendered)
    raise SystemExit(0 if report["passed"] else 1)


if __name__ == "__main__":
    main()
