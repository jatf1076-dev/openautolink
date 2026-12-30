# Resetting iPhone Bluetooth after wireless CarPlay connects

This branch keeps wireless CarPlay going when the iPhone's Bluetooth goes off, and brings it back by itself if it drops. That makes a simple trick possible: an iOS shortcut turns the iPhone's Bluetooth off and on again once CarPlay has connected, and OpenAutoLink (OAL) handles the reconnect without a tap.

It applies to **wireless CarPlay** only. USB CarPlay and Android Auto are unchanged.

## What the owner saw

Reported by the owner of a **2027 Chevrolet Bolt** with an **iPhone SE (3rd generation)**:

| | Before | With these changes |
|---|---|---|
| Turning off the iPhone's Bluetooth during CarPlay | CarPlay disconnected instantly | CarPlay stays connected briefly |
| Audio with OAL as the car's audio source | Less stable | The most stable so far, using the Bluetooth reset |

This is one car and one phone. The reason the reset helps the audio has not been proven.

The owner's test build also contained three changes that are **not** on this branch, and each could affect the result:

- mossyhub pull request 270 (fewer CarPlay music pauses)
- RyanKriegbaum's `carplay-audio-thread-priority` branch
- eroobeeroo's `ct5-factory-carplay-fix` branch

## What OAL does

1. **Bluetooth goes off.** If the CarPlay picture is already on screen, OAL keeps the session running over Wi-Fi. It sets no time limit of its own; the iPhone can still end the session.
2. **Bluetooth comes back.** OAL tries to reach the iPhone over Bluetooth. Once the iPhone answers, OAL waits about 4 seconds for it to rejoin the car's Bluetooth.
   - If it rejoins, CarPlay keeps playing.
   - If it does not, OAL restarts CarPlay so that it can. The screen shows **Reconnecting your iPhone**, and CarPlay should return shortly after.
3. **CarPlay drops anyway.** OAL tries to reconnect up to 10 times, waiting longer between later tries. The count starts again when the iPhone rejoins the car's Bluetooth. If the iPhone leaves Wi-Fi without warning, OAL notices within about 15 seconds.

OAL waits for a phone call to finish before it restarts or reconnects. **Stop trying** ends the attempts.

## Set up the shortcut

This is the setup the Bolt owner uses. It has two parts: a shortcut that resets Bluetooth, and an automation that runs it when CarPlay connects. Menu names vary a little between iOS versions.

### 1. Add the shortcut

On the iPhone, open [BT Reset](https://www.icloud.com/shortcuts/ab72ac794581482b8fd9a34d79a1cbc4) and tap **Add Shortcut**. Look through its steps before adding it, as you would with any shared shortcut.

### 2. Run it when CarPlay connects

1. Open **Shortcuts → Automation** and create a new automation.
2. Choose **CarPlay**, then **Connects** only. Leave **Disconnects** off.
3. Set **Automation** to **Run Immediately** and leave **Notify When Run** off. On older iOS versions, turn off **Ask Before Running** instead.
4. Add the **Run Shortcut** action and choose **BT Reset**.
5. Tap **Done**. The automation should now read **When CarPlay connects**, **Run Shortcut**.
6. Try it while parked.

Any watch, headphones or other Bluetooth device connected to the iPhone also disconnects for a moment.

### Build your own instead

These times are starting points, not measured values.

| Action | Setting | Why |
|---|---|---|
| Wait | 10 seconds | The CarPlay picture must be on screen first. If Bluetooth goes off sooner, the connection fails. |
| Set Bluetooth | Off | |
| Wait | 5 seconds | Gives OAL and the car time to notice. |
| Set Bluetooth | On | OAL takes over from here. |

Use the **Set Bluetooth** action rather than the Control Center button, which only disconnects devices and leaves Bluetooth on.

### Prevent a restart loop

When OAL restarts CarPlay, the iPhone sees a new CarPlay connection, so the automation can run again. That resets Bluetooth again, which can restart CarPlay again. OAL's own limit on repeated restarts does not cover this, because Bluetooth really did go off.

If CarPlay keeps restarting, make the shortcut skip a reset that comes soon after the last one. This example has not been tested. Put these steps at the start of the shortcut:

1. **Get File** `oal-bt-reset.txt` from the Shortcuts folder, with **Error If Not Found** off.
2. **If** the file has any value, use **Get Time Between Dates** from the date in the file to the current date, in minutes.
3. Inside that, **If** the result is less than 10, use **Stop This Shortcut**.
4. After both **End If** steps, save the **Current Date** as text to `oal-bt-reset.txt`, with **Overwrite If File Exists** on.

Save the time before the reset, not after it, so that the next run can see it.

## If it does not work

Open OAL's **Diagnostics → Logs** and look for these messages:

| Message | Meaning |
|---|---|
| `CarPlay Bluetooth link ended; keeping the Wi-Fi session` | OAL noticed that Bluetooth went off and kept CarPlay running. |
| `CarPlay iPhone Bluetooth answers again` | The iPhone's Bluetooth is back. |
| `CarPlay iPhone rejoined the car's Bluetooth; CarPlay kept playing` | No restart was needed. |
| `CarPlay restarting so the iPhone can rejoin the car's Bluetooth` | OAL is restarting CarPlay. If this repeats, see [Prevent a restart loop](#prevent-a-restart-loop). |
| `CarPlay dropped; reconnecting` | CarPlay ended and OAL is trying again. |

- **CarPlay fails as soon as Bluetooth goes off:** add a **Wait** at the start of the shortcut, or make the first one longer.
- **OAL never restarts CarPlay:** on some connections the iPhone closes its Bluetooth link to OAL on purpose once setup is finished. OAL leaves those sessions alone.
- **Music still pauses repeatedly:** see [CarPlay keeps pausing](troubleshooting.md#carplay-keeps-pausing).
