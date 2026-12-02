# Third-party notices

## DPAD Messaging

Parts of the reaction support are ported from DPAD Messaging
(https://github.com/UncleAndy123/DPAD-Messaging):

- `app/src/main/kotlin/com/shomer/messages/util/ReactionParser.kt`
- `app/src/main/kotlin/com/shomer/messages/util/MessageReactions.kt`

These portions are used under the MIT License:

```
MIT License

Copyright (c) 2025 DPAD Messaging

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## android-transcoder / Android Open Source Project

`app/src/main/kotlin/net/ypresto/androidtranscoder/engine/InputSurface.java`,
`OutputSurface.java` and `TextureRender.java` come from android-transcoder
(https://github.com/ypresto/android-transcoder), which took them from the Android
Open Source Project CTS. Copyright (C) 2013 The Android Open Source Project.
Licensed under the Apache License, Version 2.0
(http://www.apache.org/licenses/LICENSE-2.0); each file keeps its license header.

## Libraries used at build time

- android-smsmms (https://github.com/tibbi/android-smsmms, a fork of
  klinker41/android-smsmms): Apache License 2.0. The file
  `app/src/main/kotlin/com/klinker/android/send_message/SystemMmsSender.kt` is
  app code (not part of that library) placed in the library's package.
- AndroidX, Material Components, Kotlin coroutines, Room, Coil: Apache License 2.0.
