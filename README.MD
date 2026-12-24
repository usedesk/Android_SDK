# Usedesk Android SDK

## This manual in other languages

Also available in [Russian](README_RU.md)

## Demo app

The ["Example" folder](https://github.com/usedesk/Android_SDK/tree/master/app/src/main/java/ru/usedesk/sample) of this repository contains a demo project that serves as an example of embedding the Usedesk chat SDK into a client application. You can use it to get acquainted with the basic functionality of the application and test the SDK.

## Adding a library to the project

### Minimal Android version

At the moment, the minimum version of the OS that is supported by the SDK — **Android 7.0 (API 24)**

### Build requirements

The SDK requires `compileSdk` 36 or newer and Android Gradle Plugin 8.9.1 or newer. These requirements come from the SDK and dependency AAR metadata.

The libraries target JVM 17 and are compiled with Kotlin 2.4.20. The application's Kotlin compiler must support metadata produced by this version.

### SDK components

**[Chat SDK](https://github.com/usedesk/Android_SDK/tree/master/chat-sdk/src/main/java/ru/usedesk/chat_sdk/)** — chat library

**[Chat GUI](https://github.com/usedesk/Android_SDK/tree/master/chat-gui/src/main/java/ru/usedesk/chat_gui/)** — library for embedding ready-to-use GUI (includes **Chat SDK**)

**[KnowledgeBase SDK](https://github.com/usedesk/Android_SDK/tree/master/knowledgebase-sdk/src/main/java/ru/usedesk/knowledgebase_sdk/)** — library for working with the Knowledge Base

**[KnowledgeBase GUI](https://github.com/usedesk/Android_SDK/tree/master/knowledgebase-gui/src/main/java/ru/usedesk/knowledgebase_gui/)** — library for embedding ready-to-use GUI (includes **KnowledgeBase SDK**)

### Steps to add the SDK to a project

Add a line to `build.gradle` of your project:

```
allprojects {
  repositories {
    ...
    maven { url "https://jitpack.io" }
  }
}
```

Add to the dependencies `build.gradle` of your module following lines:

```
//Chat SDK
implementation "com.github.Usedesk.Android_SDK:chat-sdk:$usedeskSdkVersion"
//Chat GUI
implementation "com.github.Usedesk.Android_SDK:chat-gui:$usedeskSdkVersion"
//Knowlage Base SDK
implementation "com.github.Usedesk.Android_SDK:knowledgebase-sdk:$usedeskSdkVersion"
//Knowlage Base GUI
implementation "com.github.Usedesk.Android_SDK:knowledgebase-gui:$usedeskSdkVersion"
```

Add to Manifest file:

```xml

<uses-permission android:name="android.permission.INTERNET" />

    <!--To attach a photo from a camera to chat-->
<uses-permission android:name="android.permission.CAMERA" />

    <!--Only when using the foreground notification service-->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING" />

    <!--Since Android 13 notifications are shown only after this permission is granted-->
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
```

## Initializing a Chat

### Parameters used in SDK configuration

Chat configuration is set in the file [**UsedeskChatConfiguration**](https://github.com/usedesk/Android_SDK/tree/master/chat-sdk/src/main/java/ru/usedesk/chat_sdk/entity/UsedeskChatConfiguration.kt):

Where * — required parameter

| **Parameter**              | **Type**                | **Description**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
|----------------------------|-------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **urlChat***               | String                  | **Server URL for SDK chats**<br/>By default: `https://pubsubsec.usedesk.ru`<br/>If you use server version of Usedesk on your own server, value may be different for you. Check with support for valid URL — support@usedesk.com                                                                                                                                                                                                                                                                                                                                                     |
| **urlChatApi***            | String                  | **URL to work with Usedesk API**<br/>By default: `https://secure.usedesk.ru`<br/>A trailing `/uapi` is also accepted; the SDK does not duplicate it.<br/>If you use server version of Usedesk on your own server, value may be different for you. Check with support for valid URL — support@usedesk.com                                                                                                                                                                                                                                                                                                                                                    |
| **companyId***             | String                  | **Company ID in Usedesk**<br/>[How to find a company ID](https://en.usedocs.com/article/6396)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| **channelId***             | String                  | **ID of the chat channel through which messages from the application will be placed at Usedesk**<br/>[How to create and set up a channel](https://en.usedocs.com/article/16616)                                                                                                                                                                                                                                                                                                                                                                                                     |
| **clientId***              | String                  | **Unique client identifier**<br/>Binds saved configuration, client token and cached data to a specific user on the device. Use a stable per-user value so the SDK can correctly restore the chat state on next launches.                                                                                                                                                                                                                                                                                                                                                            |
| **messagesPageSize**       | Int                     | **Number of loaded messages when starting the chat**<br/>When client open a chat, a specified number of messages are loaded. As client scrolls chat, 20 more messages are loaded                                                                                                                                                                                                                                                                                                                                                                                                    |
| **clientToken**            | String?                 | **A unique token that uniquely identifies the user and his conversation**<br/>The token is provided in the callback after the initialization of the chat and is linked to the mail-phone-user name.<br/>To identify different users on the same device, you must store and pass the received token to the initialization method<br/>By specifying `null` the library itself will use the saved token on the device used earlier with the same `clientEmail`, `clientPhoneNumber`, `clientName` fields in the configuration.<br/>By specifying `""` the saved token will not be used |
| **clientEmail**            | String?                 | **Client Email**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| **clientName**             | String?                 | **Client name**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| **clientNote**             | String?                 | **Text of note**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| **clientPhoneNumber**      | Long?                   | **Client Phone**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| **clientAdditionalId**     | String?                 | **Additional customer ID**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| **clientInitMessage**      | String?                 | **Automatic message**<br/>Sent immediately after initialization on behalf of the client                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| **clientAvatar**           | String?                 | **Customer avatar image**<br/>Path to the image file. <br/>If set, then sdk will send the avatar at a time                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| **cacheMessagesWithFile**  | Boolean                 | **Cache draft messages together with attached files**<br/>By default: `true`. If `false`, the draft cache will not preserve attached files between sessions.                                                                                                                                                                                                                                                                                                                                                                                                                        |
| **additionalFields**       | Map<Long, String>       | **Collection of additional request fields**<br/>Where `key` is the field ID, `value` is the field value. <br/>Field values depend on the type, for checkboxes - `"true"` / `"false"`, for list boxes - text that exactly matches the text of the list value, for text - any text.                                                                                                                                                                                                                                                                                                   |
| **additionalNestedFields** | List<Map<Long, String>> | **List of collections of nested lists**<br/>Each list item is a collection of values of one nested list, where `key` is the field ID, `value` is the field value with text that exactly matches the text of the list value.                                                                                                                                                                                                                                                                                                                                                         |

### Local notification service configuration

> **Deprecated.** The local notification service is a legacy mechanism: on recent Android versions a background service is not effective, the system restricts it and stops it together with the application process. Use Usedesk push notifications instead. The service will be removed in the future.

The SDK can send notifications about new messages if the application is running and a connection to the chat server is established.

To enable the local notification service, you need to create 2 own classes:

1) Service inherited from [UsedeskForegroundNotificationsService](https://github.com/usedesk/Android_SDK/tree/master/chat-sdk/src/main/java/ru/usedesk/chat_sdk/service/notifications/view/UsedeskForegroundNotificationsService.kt), where you can override the following methods:

| **Method**                  | **Returning type** | **Event description**                           |
|-----------------------------|--------------------|-------------------------------------------------|
| **getContentPendingIntent** | PendingIntent?     | **Action on click on a notification**           |
| **getDeletePendingIntent**  | PendingIntent?     | **Action on removing a notification**           |
| **getClosePendingIntent**   | PendingIntent?     | **Action on closing a foreground notification** |
| **getChannelId**            | String             | **Notification channel number**                 |
| **getChannelTitle**         | String             | **Notification channel name**                   |
| **createNotification**      | Notification?      | **Creating a notification**                     |

2) Factory inherited from [UsedeskNotificationsServiceFactory](https://github.com/usedesk/Android_SDK/tree/master/chat-sdk/src/main/java/ru/usedesk/chat_sdk/service/notifications/UsedeskNotificationsServiceFactory.kt) to override the method:

| **Method**          | **Returning type** | **Event description** |
|---------------------|--------------------|-----------------------|
| **getServiceClass** | Class \<?>         | **Class of service**  |

After creating classes, you can use the factory in the SDK:

```kotlin
UsedeskChatSdk.setNotificationsServiceFactory(CustomNotificationsServiceFactory())
```

Declare the service in the manifest with the `remoteMessaging` type — since Android 14 the system refuses to start a foreground service without it:

```xml
<service
    android:name=".CustomNotificationsService"
    android:exported="false"
    android:foregroundServiceType="remoteMessaging" />
```

### Using with GUI

To run the SDK with a ready-made chat user interface (GUI), use [UsedeskChatScreen](https://github.com/usedesk/Android_SDK/tree/master/chat-gui/src/main/java/ru/usedesk/chat_gui/chat/UsedeskChatScreen.kt). For example, using the `newInstance` method:

```kotlin
supportFragmentManager.beginTransaction()
  .replace(
    R.id.container,
    UsedeskChatScreen.newInstance(chatConfiguration)
  ).commit()
```

To use with Jetpack Navigation, you can use the `createBundle` method, for example:

```kotlin
navController.navigate(
  R.id.action_configurationScreen_to_usedeskChatScreen,
  UsedeskChatScreen.createBundle(chatConfiguration)
)
```

The `newInstance` and `createBundle` methods take the following arguments:

| **Argument**                       | **Type**                 | **Description**                                                                                        |
|------------------------------------|--------------------------|--------------------------------------------------------------------------------------------------------|
| **usedeskChatConfiguration**       | UsedeskChatConfiguration | `UsedeskChatScreen` assumes the responsibility of calling the `UsedeskChatSdk.setConfiguration` method |
| **agentName**                      | String?                  | If set, all agent names in the chat will be replaced by the value of the parameter                     |
| **rejectedFileExtensions**         | Collection\<String>?     | List of file extensions marked as dangerous (the `onFileClick` method of the parent is called anyway)  |
| **messagesDateFormat**             | String?                  | If set, changes the format of the message group date display                                           |
| **messageTimeFormat**              | String?                  | If set, changes the format of the message time display                                                 |
| **adaptiveTextMessageTimePadding** | Boolean                  | If `true` is set, shifts the text of messages relative to the time                                     |
| **groupAgentMessages**             | Boolean                  | If `true` is set, groups messages from the same agent                                                  |
| **supportWindowInsets**            | Boolean                  | If `true`, the screen accounts for window insets (status / navigation bars) when laying out content    |

For the fragment to work fully it is necessary to:

1) The screen handles the system back button itself through `OnBackPressedDispatcher`, including predictive back (targetSdk 36). Forwarding the event from the activity is not needed; the `onBackPressed()` method of the SDK fragments was removed in 4.8.0 — if your code called it, drop the call

2) Implement the [UsedeskOnFileClickListener](https://github.com/usedesk/Android_SDK/tree/master/chat-gui/src/main/java/ru/usedesk/chat_gui/UsedeskOnFileClickListener.kt) interface by overriding the
   `onFileClick` method

Example:

```kotlin
override fun onFileClick(usedeskFile: UsedeskFile) {
  supportFragmentManager.beginTransaction()
    .replace(R.id.container, UsedeskShowFileScreen.newInstance(usedeskFile))
    .addToBackStack(UsedeskShowFileScreen::class.java.name)
    .commit()
  //or
  navController.navigate(
    R.id.action_usedeskChatScreen_to_usedeskShowFileScreen,
    UsedeskShowFileScreen.createBundle(usedeskFile)
  )
}
```

When an agent deletes the message containing the open file or image, `UsedeskShowFileScreen` disables the controls and closes. To return to the chat, use a `NavController` or the named `FragmentManager` back stack entry shown above. Calling `replace()` without adding the transaction to the back stack discards the previous fragment.

For a custom viewer, handle `removedMessages` in `UsedeskActionListener.onModel`.

3) Implement the [UsedeskOnDownloadListener](https://github.com/usedesk/Android_SDK/tree/master/chat-gui/src/main/java/ru/usedesk/chat_gui/UsedeskOnDownloadListener.kt) interface as a parent by overriding the
   `onDownload` method.

Your app owns the download. To cancel it on deletion, handle `removedMessages` in `UsedeskActionListener.onModel`. The [sample](app/src/main/java/ru/usedesk/sample/ui/main/ChatDownloads.kt) associates a message with a specific `DownloadManager` request and checks its status before cancellation.

4) To bind a ViewModel lifecycle to a parent, you need to implement the [UsedeskChatViewModelStoreOwner](https://github.com/usedesk/Android_SDK/tree/master/chat-gui/src/main/java/ru/usedesk/chat_gui/chat/UsedeskChatViewModelStoreOwner.kt) interface

5) To receive a client token, implement the [UsedeskOnClientTokenListener](https://github.com/usedesk/Android_SDK/tree/master/chat-gui/src/main/java/ru/usedesk/chat_gui/UsedeskOnClientTokenListener.kt) interface as a parent

6) Implement the [UsedeskOnChatInitedListener](https://github.com/usedesk/Android_SDK/tree/master/chat-gui/src/main/java/ru/usedesk/chat_gui/UsedeskOnChatInitedListener.kt) interface as a parent to track when the chat is initialized

7) To correctly work with a camera photo attachment, you need to add the following lines to the `AndroidManifest.xml` file:

```
<provider
  android:name="androidx.core.content.FileProvider"
  android:authorities="${applicationId}.provider"
  android:exported="false"
  android:grantUriPermissions="true">
  <meta-data
    android:name="android.support.FILE_PROVIDER_PATHS"
    android:resource="@xml/usedesk_provider_paths" />
</provider>
```

8) To be able to display video in full screen, the [UsedeskOnFullscreenListener](https://github.com/usedesk/Android_SDK/tree/master/common-gui/src/main/java/ru/usedesk/common_gui/UsedeskOnFullscreenListener.kt) interface must be implemented

### Using without a GUI

To work with chat without GUI you need to perform the following steps:

1) Set the configuration and initialize chat:

```kotlin
UsedeskChatSdk.setConfiguration(UsedeskChatConfiguration())
val usedeskChat = UsedeskChatSdk.init(requireContext())
//or
val usedeskChat = UsedeskChatSdk.init(requireContext(), UsedeskChatConfiguration())
```

2) Get an instance of `UsedeskChat` after initialization. To do this, call:

```kotlin
val usedeskChat = UsedeskChatSdk.requireInstance()
```

3) Add an event listener:

```kotlin
val listener = object : UsedeskActionListener {}
usedeskChat.addListener(listener)
```

In order to remove the listener, you need to call the corresponding method:

```kotlin
usedeskChat.removeListener(listener)
```

4) When you have finished working with the chat, to free the resources you need to call following method:

```kotlin
UsedeskChatSdk.release(false)
```

If you pass `false` to the method, the resources will only be released if all listeners have been deleted. If you pass the value `true`, the resources will be released immediately.

**Switching users.** Before initializing again with a different configuration, call `UsedeskChatSdk.release(true)`, or make sure every listener is removed so that `release(false)` takes effect. Until the previous chat is released, a new configuration passed to `init` is ignored and the chat keeps running for the previous user.

**Callback threads.** `UsedeskActionListener`, `IFileUploadProgressListener` and the `onResult` callbacks of `createChat` and `sendOfflineForm` are invoked on a background thread. Switch to the main thread yourself before touching the UI.

Attempting to retrieve an instance without initializing or after release will raise an exception.

5) Use interface to listen to chat events [UsedeskActionListener](https://github.com/usedesk/Android_SDK/tree/master/chat-sdk/src/main/java/ru/usedesk/chat_sdk/entity/UsedeskActionListener.kt):

| **Method**      | **Event description**                             |
|-----------------|---------------------------------------------------|
| **onModel**     | **Chat model, new, updated and deleted messages** |
| **onException** | **The exception that has risen**                  |

### Starting and stopping the local notification service

> **Deprecated**, see [Local notification service configuration](#local-notification-service-configuration).

Starting the notification service:

```kotlin
UsedeskChatSdk.startService(context)
```

Stopping the notification service:

```kotlin
UsedeskChatSdk.stopService(context)
```

### Error Logging

To log server response processing errors, you can use the class `UsedeskLog`:

- `enable()` — enabling logging.
- `disable()` — disabling logging.
- `addLogListener(logListener: (String) -> Unit)` — adding the log listener.
- `removeLogListener(logListener: (String) -> Unit)` — removing the log listener.

## Initializing the Knowledge Base

### Configuration

The configuration of the Knowledge Base is set in the file [UsedeskKnowledgeBaseConfiguration](https://github.com/usedesk/Android_SDK/tree/master/knowledgebase-sdk/src/main/java/ru/usedesk/knowledgebase_sdk/entity/UsedeskKnowledgeBaseConfiguration.kt):

Where * — required parameter

| **Parameter**   | **Type** | **Description**                                                                                                                                                                                                                  |
|-----------------|----------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **urlApi***     | String   | **URL to work with Usedesk API**<br/>By default: `https://secure.usedesk.ru`<br/>A trailing `/uapi` is also accepted; the SDK does not duplicate it.<br/>If you use server version of Usedesk on your own server, value may be different for you. Check with support for valid URL — support@usedesk.com |
| **accountId***  | String   | **Knowledge Base ID**<br/>[How to create a Knowledge Base](https://en.usedocs.com/article/7182)                                                                                                                                  |
| **token***      | String   | **Usedesk API Token**<br/>[How to get API Token](https://en.usedocs.com/article/10169)                                                                                                                                           |
| **clientEmail** | String?  | **Client email**                                                                                                                                                                                                                 |
| **clientName**  | String?  | **Client name**                                                                                                                                                                                                                  |

### Using with the GUI

Use [UsedeskKnowledgeBaseScreen](https://github.com/usedesk/Android_SDK/tree/master/knowledgebase-gui/src/main/java/ru/usedesk/knowledgebase_gui/screen/UsedeskKnowledgeBaseScreen.kt) to use a ready-made user interface, for example using the `newInstance` method:

```kotlin
supportFragmentManager().beginTransaction()
  .replace(
    R.id.container,
    UsedeskKnowledgeBaseScreen.newInstance(
      configuration = UsedeskKnowledgeBaseConfiguration(),
      withSupportButton = true,
      deepLink = DeepLink.Article(articleId = 123L, noBackStack = true)
    )
  ).commit()
```

You can use the `createBundle` method for use with Jetpack Navigation.

Example:

```kotlin
navController.navigate(
  R.id.action_configurationScreen_to_usedeskKnowledgeBaseScreen,
  UsedeskKnowledgeBaseScreen.createBundle(
    configuration = UsedeskKnowledgeBaseConfiguration(),
    withSupportButton = true,
    deepLink = DeepLink.Article(articleId = 123L, noBackStack = true)
  )
)
```

For the fragment to work properly it is necessary to:

1) The screen handles the system back button itself through `OnBackPressedDispatcher`, including predictive back (targetSdk 36). Forwarding the event from the activity is not needed; the `onBackPressed()` method of the SDK fragments was removed in 4.8.0 — if your code called it, drop the call

2) Implement the [UsedeskOnSupportClickListener](https://github.com/usedesk/Android_SDK/tree/master/knowledgebase-gui/src/main/java/ru/usedesk/knowledgebase_gui/screen/UsedeskOnSupportClickListener.kt) interface as a parent, overriding the
   `onSupportClick()` method,

Example:

```kotlin
override fun onSupportClick() {
  supportFragmentManager().beginTransaction()
    .replace(R.id.container, UsedeskChatScreen().newInstance())
    .commit()
}
```

3) To process clicks on links in articles, you need to implement [UsedeskOnWebUrlListener](https://github.com/usedesk/Android_SDK/tree/master/knowledgebase-gui/src/main/java/ru/usedesk/knowledgebase_gui/screen/UsedeskOnWebUrlListener.kt) interface as a parent.

### Using without a GUI

To work with the Knowledge Base without GUI you need to perform the following steps:

1) Initialize the Knowledge Base:

```kotlin
val usedeskKnowledgeBase =
  UsedeskSdk.initKnowledgeBase(context, UsedeskKnowledgeBaseConfiguration())
//or
UsedeskKnowledgeBaseSdk.setConfiguration(UsedeskKnowledgeBaseConfiguration())
val usedeskKnowledgeBase = UsedeskSdk.initKnowledgeBase(context)
```

2) Get a class object at any place:

```kotlin
val usedeskKnowledgeBase = UsedeskKnowledgeBase.requireInstance()
```

3) Release the object:

```kotlin
UsedeskKnowledgeBaseSdk.release()
```

If you try to retrieve an instance without initializing the Knowledge Base, or after the object has been released, an exception will be raised.

## GUI localization

SDK supports the following languages:

- English (default),
- Russian,
- Spanish,
- Portuguese.

In addition, you can change an existing language or add a new one. To do this, you need to copy the resources from the files that refer to `@string/usedesk_string` and add them to the strings.xml of your project, substituting the necessary values:
- 

- **common-gui** [strings.xml](https://github.com/usedesk/Android_SDK/blob/master/common-gui/src/main/res/values/strings.xml "strings.xml")
- **chat-gui** [strings.xml](https://github.com/usedesk/Android_SDK/blob/master/chat-gui/src/main/res/values/strings.xml "strings.xml")
- **knowledgebase-gui** [strings.xml](https://github.com/usedesk/Android_SDK/blob/master/knowledgebase-gui/src/main/res/values/strings.xml "strings.xml")

In the case of changing string resource references when customizing an application, changing string resources in this way may not have the desired result.

## Documentation

Methods to work with the SDK, element customization, and bugs are described in our documentation: [https://sdk.usedocs.com](https://sdk.usedocs.com/)
