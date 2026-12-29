import os
import sys
import zipfile


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    build = os.path.join(here, sys.argv[1] if len(sys.argv) > 1 else "build")
    base = os.path.join(build, "base.apk")
    out = os.path.join(build, "unsigned.apk")
    dex = os.path.join(build, "dex", "classes.dex")
    # An AAR placed next to the build output (e.g. build11/nwt.aar) wins, so
    # experimental builds can embed fresh Go bindings without touching libs/.
    local_aar = os.path.join(build, "nwt.aar")
    aar = local_aar if os.path.exists(local_aar) else os.path.join(here, "libs", "nwt.aar")
    with zipfile.ZipFile(base, "r") as zin, \
            zipfile.ZipFile(aar, "r") as zaar, \
            zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            info = zipfile.ZipInfo(item.filename, date_time=item.date_time)
            info.compress_type = item.compress_type
            info.external_attr = item.external_attr
            zout.writestr(info, data)
        zout.write(dex, "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
        for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
            entry = "jni/%s/libgojni.so" % abi
            try:
                data = zaar.read(entry)
            except KeyError:
                raise SystemExit("missing " + entry + " in " + aar)
            info = zipfile.ZipInfo("lib/%s/libgojni.so" % abi, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_STORED
            info.external_attr = 0o100644 << 16
            zout.writestr(info, data)
    print("wrote", out, os.path.getsize(out))


if __name__ == "__main__":
    main()
