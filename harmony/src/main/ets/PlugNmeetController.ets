/**
 * Controller attached to PlugNmeetMeetingView so the host ArkTS Page can delegate
 * `onBackPress()` to the in-meeting Leave/End confirmation modal.
 */
export class PlugNmeetController {
  private gracefulCloseHandler: (() => void) | null = null;

  /** @internal */
  bindGracefulClose(handler: (() => void) | null): void {
    this.gracefulCloseHandler = handler;
  }

  /**
   * Call inside your host Page's `onBackPress()` and return `true`.
   * Opens the in-meeting "Leave / End Meeting" modal; once confirmed,
   * `callbacks.onMeetingClosed` will fire so you can pop the route.
   */
  requestGracefulClose(): boolean {
    if (this.gracefulCloseHandler !== null) {
      this.gracefulCloseHandler();
      return true;
    }
    return false;
  }
}
