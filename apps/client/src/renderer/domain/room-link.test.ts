import { invitationFromArgs } from '../../shared/invite'
import { describe, expect, it } from 'vitest'
import { createRoomLink, roomCodeFromRoute } from './room-link'

describe('room links', () => {
  it('creates a zero-install web URL for a room', () => {
    expect(createRoomLink('https://share.example.com', 'abcd-2345')).toBe(
      'https://share.example.com/ABCD2345',
    )
  })

  it('accepts valid route params and rejects unrelated paths', () => {
    expect(roomCodeFromRoute('abcd2345')).toBe('ABCD2345')
    expect(roomCodeFromRoute(['WXYZ6789'])).toBe('WXYZ6789')
    expect(roomCodeFromRoute('settings')).toBe('')
  })
})

it('only forwards Concord invites from startup and second-instance arguments', () => {
  expect(invitationFromArgs(['Concord.exe', '--', 'concord://abcd2345/'])).toBe('ABCD2345')
  expect(invitationFromArgs(['https://concord.opeixoto.com/abcd2345?ref=web'])).toBe('ABCD2345')
  expect(invitationFromArgs(['concord://ABCD2345/x', 'concord://user@ABCD2345', 'concord://ABCD1234',
    'https://other.example/ABCD2345', '--url=concord://ABCD2345'])).toBeUndefined()
})
