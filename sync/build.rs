fn main() {
    let protoc = protoc_bin_vendored::protoc_bin_path().expect("vendored protoc");
    unsafe { std::env::set_var("PROTOC", protoc) };
    println!("cargo:rerun-if-changed=../proto/dirtblock.proto");
    prost_build::compile_protos(&["../proto/dirtblock.proto"], &["../proto"]).expect("compile protos");
}
