import { common, wantAgent } from '@kit.AbilityKit';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { window } from '@kit.ArkUI';
import { BusinessError } from '@kit.BasicServicesKit';

/**
 * Manages HarmonyOS NEXT screen wake-lock and VoIP continuous background task
 * so WebRTC meeting audio survives backgrounding and never auto-sleeps.
 */
export class PlugNmeetKeepAlive {

  private static bgTaskRunning: boolean = false;

  static async setKeepScreenOn(context: common.UIAbilityContext, keepOn: boolean): Promise<void> {
    try {
      const win = await window.getLastWindow(context);
      await win.setWindowKeepScreenOn(keepOn);
    } catch {
      // Ignore on unsupported window environments
    }
  }

  static async startBackgroundAudio(context: common.UIAbilityContext): Promise<boolean> {
    if (PlugNmeetKeepAlive.bgTaskRunning) {
      return true;
    }
    try {
      const info: wantAgent.WantAgentInfo = {
        wants: [
          {
            bundleName: context.abilityInfo.bundleName,
            abilityName: context.abilityInfo.name
          }
        ],
        actionType: wantAgent.OperationType.START_ABILITY,
        requestCode: 0,
        actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG]
      };
      const agent = await wantAgent.getWantAgent(info);
      try {
        await backgroundTaskManager.startBackgroundRunning(
          context,
          ['audioPlayback', 'audioRecording'],
          agent
        );
      } catch {
        await backgroundTaskManager.startBackgroundRunning(
          context,
          backgroundTaskManager.BackgroundMode.AUDIO_PLAYBACK,
          agent
        );
      }
      PlugNmeetKeepAlive.bgTaskRunning = true;
      return true;
    } catch (err) {
      const bizErr = err as BusinessError;
      console.warn(`[PlugNmeetKeepAlive] startBackgroundRunning skipped: ${bizErr.code} ${bizErr.message}`);
      return false;
    }
  }

  static async stopBackgroundAudio(context: common.UIAbilityContext): Promise<void> {
    if (!PlugNmeetKeepAlive.bgTaskRunning) {
      return;
    }
    PlugNmeetKeepAlive.bgTaskRunning = false;
    try {
      await backgroundTaskManager.stopBackgroundRunning(context);
    } catch {
      // Ignore if already stopped
    }
  }
}
