//! Compile the updater integrity checks only on a native macOS build host.
use std::env;
use std::path::PathBuf;
use std::process::Command;

fn main() {
    if !cfg!(target_os = "macos") || env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("macos") {
        return;
    }
    assert_eq!(
        env::var("CARGO_CFG_TARGET_ARCH").as_deref(),
        Ok("aarch64"),
        "HacBox for macOS requires an Apple Silicon target"
    );
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    let mut archive = Command::new("xcrun");
    archive
        .args(["libtool", "-static", "-o"])
        .arg(out.join("libhacbox_host.a"));
    let root = PathBuf::from("../../installer/macos");
    println!("cargo:rerun-if-changed=../../../core-daemon/internal/mactun/signing_darwin.h");
    let source = root.join("update_host.m");
    let obj = out.join("update_host.o");
    println!("cargo:rerun-if-changed={}", source.display());
    let status = Command::new("xcrun")
        .args([
            "--sdk",
            "macosx",
            "clang",
            "-target",
            "arm64-apple-macos13.0",
            "-fobjc-arc",
            "-fblocks",
            "-fmodules",
            "-O2",
            "-c",
        ])
        .arg(format!(
            "-fmodules-cache-path={}",
            out.join("clang-modules").display()
        ))
        .arg(&source)
        .arg("-o")
        .arg(&obj)
        .status()
        .expect("launch macOS clang");
    assert!(status.success(), "failed to compile update_host.m");
    archive.arg(obj);
    assert!(archive.status().expect("launch libtool").success());
    println!("cargo:rustc-link-search=native={}", out.display());
    println!("cargo:rustc-link-lib=static=hacbox_host");
    for framework in ["Foundation", "CoreFoundation", "Security"] {
        println!("cargo:rustc-link-lib=framework={framework}");
    }
}
