const invite = /^(?:concord:\/\/|https:\/\/concord\.opeixoto\.com\/)([ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8,12})\/?(?:[?#].*)?$/i

export function invitationFromArgs(args: string[]): string | undefined {
  for (const arg of args) {
    const code = invite.exec(arg)?.[1]
    if (code) return code.toUpperCase()
  }
}
