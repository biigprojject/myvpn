# Adding the two optional GitHub Actions files from a phone

GitHub's upload box **cannot** receive folders whose name starts with a dot,
so `.github/` never arrives when you drag the zip. That is normal and harmless:
the APK build file is already in your repo from before.

If you want the extra safety check (`config-selftest`) on your repo, do this —
it takes five taps:

1. Open your repo in the phone browser → `github.com/biigprojject/myvpn`
2. Tap **Add file → Create new file**
3. In the name box type exactly:

   `.github/workflows/config-selftest.yml`

   (typing the `/` characters creates the folders automatically)
4. Copy the whole content of `.github/workflows/config-selftest.yml` from this
   zip into the big text box.
5. Scroll down → **Commit changes**.

After that, every upload you do will also run a check that the app's config
shapes are still valid. It does not build anything and cannot break the APK.

Nothing else is needed. You do not have to add `collect.yml` again unless it is
missing from the Actions list.
