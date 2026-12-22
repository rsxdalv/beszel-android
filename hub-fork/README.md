Backup of the "Beszel Droid" hub fork as a patch on upstream v0.21.2:

    git clone -b v0.21.2 https://github.com/henrygd/beszel beszel-droid
    cd beszel-droid && git am --keep-cr ../beszel-android/hub-fork/beszel-droid-on-v0.21.2.patch
