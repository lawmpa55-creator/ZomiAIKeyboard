# Zomi AI Keyboard
This project is based on HeliBoard revision 106386356f0ff5b13ab6617bca4d1cea4d9513e6 (heliBorg/HeliBoard). Upstream notices and license texts remain in this tree. Zomi-specific changes use the existing HeliBoard engine and internal layouts. This project is not made by or affiliated with Google or Gboard.

`./gradlew assembleDebugNoMinify` builds a test APK using the Android SDK, NDK, and versions declared by upstream. The separate application ID allows installing alongside stock HeliBoard. For distribution, use a maintained release signing key and offer recipients corresponding source, including these modifications, under the applicable upstream license terms.

Zomi has a bundled starter word list. Voice sends only an explicitly recorded clip to the remote service; typing locally does not require the service. The Gemini key belongs only on the backend. The translator button opens the translation page without sending text from the active field. This source does not include a Gemini key.

## Release checks
- First enable Zomi AI Keyboard, then enable and switch between Zomi (Tedim) and English. Check that Zomi (Tedim) appears on the spacebar.
- Type a Zomi phrase using key taps, accept a dictionary suggestion, and exercise the symbol and emoji panels. Compare height, spacing, rounding and toolbar order against the supplied reference on the same device.
- Test committed Zomi speech in a real text field and test with microphone permission denied, focus changes, a password field, network failure, and an empty recording.
- Translate a non-sensitive Zomi sample and check both directions, anonymous access and the free quota limit.
- This upstream revision has no bundled Burmese layout. Existing upstream features and layouts are not removed.
