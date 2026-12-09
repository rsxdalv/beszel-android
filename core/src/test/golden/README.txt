Golden CBOR vectors in ../resources/golden/*.cbor were produced by the REAL Beszel v0.21.2 structs and
fxamacker/cbor v2 (not by this library):

  cp -r <beszel v0.21.2 source tree> work/beszel
  mkdir -p work/beszel/cmd/goldengen && cp goldengen/main.go work/beszel/cmd/goldengen/
  cd work/beszel && GOFLAGS=-mod=mod GOPROXY=off go run ./cmd/goldengen gen <outdir>

`goldengen decode <file> response|combined|request` decodes bytes (e.g. produced by this library) with the same
Go structs and prints a diagnostic notation + JSON; used for the Kotlin -> Go interop check.
