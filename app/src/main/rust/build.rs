use std::{env, path::PathBuf, process::Command};

fn main() {
    if env::var("CARGO_CFG_TARGET_OS").unwrap() != "android" {
        return;
    }
    println!("cargo:rerun-if-env-changed=GLSLC");
    let output = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    for file in ["map.vert", "map.frag"] {
        let path = format!("shaders/{file}");
        println!("cargo:rerun-if-changed={path}");
        let status = Command::new(env::var_os("GLSLC").unwrap_or_else(|| "glslc".into()))
            .args(["-O", "--target-env=vulkan1.0", &path, "-o"])
            .arg(output.join(format!("{file}.spv")))
            .status()
            .expect("Run glslc from the Android NDK");
        assert!(status.success(), "Could not compile {file}");
    }
}
