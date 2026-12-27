fn main() {
    let protoc = protoc_bin_vendored::protoc_bin_path().expect("vendored protoc");
    unsafe { std::env::set_var("PROTOC", protoc) };
    println!("cargo:rerun-if-changed=../proto/dirtblock.proto");
    prost_build::compile_protos(&["../proto/dirtblock.proto"], &["../proto"]).expect("compile protos");
    // The release script sets DIRTBLOCK_BUILD; any other build is build 0.
    println!("cargo:rerun-if-env-changed=DIRTBLOCK_BUILD");
    let build = std::env::var("DIRTBLOCK_BUILD").unwrap_or_default();
    let build: u64 = if build.is_empty() { 0 } else { build.parse().expect("DIRTBLOCK_BUILD must be a number") };
    println!("cargo:rustc-env=DIRTBLOCK_BUILD_NUM={build}");
}
