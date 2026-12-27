# Install EvenSteven (early test version)

**This is an early test version. It isn't on Google Play yet, and this guide is only for people who were invited to try it.**

Updated 27 December 2026. Written for EvenSteven 1.1.9-dev. This guide applies until the app is on Google Play.

EvenSteven is a phone app for Android. Use it for ordinary calls, then tell us what worked, what didn't and what confused you. You don't need any technical knowledge.

## Try it if a missed call now and then won't hurt

**A good fit**

- You have an Android phone with Android 11 or newer, and a working SIM.
- You make or get a few calls most weeks.
- You can spend about 30 minutes on the test calls, then keep using the app for a while.
- You're happy to tell us when something feels wrong, even if it's small.

**Please wait for a later version**

- You're on call for work, or someone depends on reaching you.
- This phone is your only way to call for help.
- You use an iPhone. EvenSteven is only for Android.

## You can switch back at any time

EvenSteven takes over as your phone app, so it handles your real calls. This is unfinished software: a call may not ring, connect or sound right.

### Go back to your old phone app

1. Open your phone's **Settings**, then **Apps**.
2. Open **Default apps**. On a Samsung it's **Choose default apps**.
3. Tap **Phone app** and pick the one you had before.

Your contacts stay on the phone. Try this once before you start, so you know the way.

### Emergencies

- **Never call 911 or another emergency number as a test.**
- Keep another way to call for help within reach.
- In a real emergency, use whichever phone or app is quickest. If EvenSteven gets in the way, use your old phone app or another phone.

## Set up takes a few minutes

### 1. Install the app

1. Use the file or link you were sent. **Install only from the file or link sent by the person who invited you**, not a copy from anyone else.
2. Open the file. Android will ask whether the app you opened it from may install apps. Allow it and install EvenSteven.
3. Turn that permission off again afterwards.

If your phone shows a warning you're not sure about, stop and ask the person who invited you.

### 2. Allow restricted settings

Android protects you by limiting apps that don't come from an app store. Do this before you make EvenSteven your phone app:

1. Open your phone's **Settings**, then **Apps**, then **EvenSteven**.
2. Tap the three dots at the top right.
3. Tap **Allow restricted settings** and follow what your phone asks.

**Can't see that choice?** It may only appear after Android has refused once. Go on to step 3. If Android refuses, come back here and look again.

Only do this for an app you trust. It lets the app ask for access to sensitive things, such as your calls.

### 3. Make EvenSteven your phone app

1. Open EvenSteven. At **Set EvenSteven as default phone app**, tap **Set default** and confirm.
2. Allow the permissions below when Android asks.

**If Android refuses,** you'll see a message like "App was denied access to be default Phone app". Nothing is broken. Do step 2, then try this step again.

What each permission is for:

- **Phone and call history:** to make and answer calls and show your recent ones.
- **Contacts:** to show names in place of numbers.
- **Notifications:** to tell you about incoming and missed calls.
- **Microphone:** for the sound of internet calls.
- **Nearby devices:** to use a Bluetooth headset or car.

### Skip these for now

Keep your usual texting app. You also don't need to turn on call screening or add an internet phone line (SIP). If you already use SIP, there's an [optional part](#optional-only-if-you-already-use-sip) for you.

### Getting a new test version

The person who invited you will send you a new file or link. Install it over the old version. Don't uninstall the old one for this, because that deletes your EvenSteven settings. If Android won't install it over the old one, ask them before you remove anything.

### When version 1.2.0 comes out

The released version, 1.2.0, won't install over a test version. You'll need to uninstall the test version once, which deletes your EvenSteven settings. Back them up first:

1. Wait until the person who invited you tells you the release is out. Don't do this before then.
2. In EvenSteven, tap the gear to open **Lines & Settings**. Under **Back up and restore**, tap **Back up settings**.
3. Choose a passphrase and remember it. It can't be recovered. Save the file outside the app, such as in your phone's Downloads folder.
4. Go back to your old phone app, so your phone always has one.
5. Uninstall the test version, then install the released one and set it up again.
6. Under **Back up and restore**, tap **Restore settings**. Choose the same file and enter your passphrase.

The backup covers your phone lines, Tailscale sign-in and preferences. Texts on internet lines, call history and favorites may not come back. Texts you sent or received with your SIM stay on your phone.

Can't find **Back up settings**, or it didn't save? Ask the person who invited you before you uninstall.

## Make these five calls

Ask a friend to help. Then tell the person who invited you what happened on each call, and your phone model and Android version.

### Call a friend

Call them from your contacts or the dial pad. Talk for a minute, then hang up.

**Check:** Did you hear each other clearly? Is the call in Recents with the right name?

### Answer while your phone is locked

Lock your phone and put it down upright. Ask your friend to call.

**Check:** Did it ring straight away? Could you answer without unlocking, then hang up?

### Miss a call

Ask your friend to call again. Let it ring out.

**Check:** Did you get a missed-call alert? Is the call at the top of Recents?

### Make a call that can't work

Turn on airplane mode and make sure Wi-Fi is off. Call your friend, then turn everything back on.

**Check:** Did the app tell you why the call failed, in words you understood?

### Use your headset or car

Connect Bluetooth and call your friend. Switch to the phone's speaker and back. In a car, stay parked.

**Check:** Did the sound move each time? Could you both still hear? Did the hang-up button on the headset or car work?

### After that, just use it

Everyday use finds things that planned tests miss. Note anything that made you stop and think, such as a message you didn't understand or a button you couldn't find.

### Optional: only if you already use SIP

SIP is a phone number that works over the internet. If you don't have one, skip this.

1. Tap the gear to open **Lines & Settings**. Under **SIP Accounts**, tap **Add**.
2. Choose your **Provider**, or **Custom SIP** if it isn't listed. Enter your **SIP ID / Extension**, **Password** and **Server / IP**, then tap **Save**.
3. Wait until the line says **Online**.
4. **Make one call** on that line. Could you both hear each other?
5. **Send one text:** open **Messages**, tap **New message** and pick your SIP line under **Send via line**. Did it arrive? Some providers don't support texts.

Tell the person who invited you how it went and which provider you use. Never send your password.

## Report a problem while it's fresh

### In the app

1. Tap the gear to open **Lines & Settings**, then find **Report a problem**.
2. Say what happened, what you did just before and what you expected.
3. Tap **Review report**. You'll see the exact text before anything leaves your phone.
4. Choose how to send it:
   - **I do not have a GitHub account:** tap **Share** and send the report to the person who invited you. Sending privately from inside the app isn't available yet.
   - **I have a GitHub account:** **this is public, and anyone can read it.** Leave out names, phone numbers and what people said on a call.

You can also just tell the person who invited you, in your own words.

### What happens to your report

- Nothing is sent unless you send it.
- Crash details are left out unless you turn them on.
- However you send it, leave out names, phone numbers and what people said on a call.

### Tell us the same day if

- your phone didn't ring for a call you know was made
- you or the other person heard nothing
- a call went out on the wrong SIM
- you couldn't answer or hang up.

If it keeps happening, switch back to your old phone app first, then report it.

## Problems we already know about

As of 27 December 2026. You don't need to report these unless yours is different or worse.

- **"No active SIM lines":** the app may say this even though your SIM works. First check that EvenSteven is your phone app (steps 2 and 3 above) and that it has the Phone permission. Then close the app and open it again. If the message stays, switch back to your old phone app and tell the person who invited you your phone model.
- **Headsets and cars:** with Bluetooth, the sound can start late or drop out. If that happens, switch to the phone's own sound. We're working on this now, so your results help a lot.
- **Two SIM cards:** if your phone asks which SIM to use for every call, a call started from another app can get stuck on "Connecting...". End it and call from EvenSteven instead.
- **Missed calls:** a missed call can take about 15 seconds to show in Recents. On some Samsung phones, both EvenSteven and Samsung's phone app tell you about the same missed call.
- **Failed calls:** the app now tells you when a call fails, but some reasons are still technical.
- **Internet lines (SIP):** calls and texts may show a number even when the person is in your contacts. If you're on an internet call and answer a SIM call with a headset button, the internet call ends. Use the Answer button on the screen.

## Three questions after a few days

Short answers are fine, and honest ones help most. Send them to the person who invited you.

1. What did you use it for?
2. What got in your way?
3. Would you use it every day? Why or why not?

Read the [EvenSteven privacy policy](https://www.aitokenfurnace.com/projects/evensteven/privacy/).

Questions? Ask the person who invited you.
