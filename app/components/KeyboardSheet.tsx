import { useTranslate } from '../i18n/context';
import { request } from '../lib/transport';
import { useEffect, useRef, useState } from 'react';
import { StyleSheet, View } from 'react-native';
import { Button, HelperText, TextInput } from 'react-native-paper';
import { errorMessage, textInsertion } from '../lib/remote';
import { Sheet } from './Sheet';

export function KeyboardSheet({ open, ready, connecting, onClose }: { open: boolean; ready: boolean; connecting: boolean; onClose: () => void }) {
  const t = useTranslate();
  const [text, setText] = useState('');
  const [sending, setSending] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(false);
  const mounted = useRef(true);
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  const send = async (enter: boolean) => {
    if (pending.current || !ready) return;
    pending.current = true; setSending(true); setError('');
    let remaining = text;
    try {
      if (remaining) {
        await request('ssap://com.webos.service.ime/insertText', textInsertion(remaining));
        remaining = ''; if (mounted.current) setText('');
      }
      if (!mounted.current) return;
      if (enter) await request('ssap://com.webos.service.ime/sendEnterKey');
      if (mounted.current) onClose();
    } catch (issue) { if (mounted.current) setError(errorMessage(issue, t)); }
    finally { pending.current = false; if (mounted.current) setSending(false); }
  };
  return <Sheet open={open} onClose={onClose} title={t('Keyboard')} subtitle={t('Type into the focused field on your TV.')}>
    <View style={styles.content}>
      <TextInput mode="outlined" label={t('Text for your TV')} placeholder={t('Search for something to watch')} value={text} onChangeText={setText} multiline numberOfLines={3} contentStyle={styles.input} autoFocus={open} disabled={sending || !ready} />
      <HelperText type={error || (!ready && !connecting) ? 'error' : 'info'}>{!ready ? connecting ? t('Reconnecting to your TV…') : t('Your TV disconnected. Reconnect to send text.') : error || t('Select a text field on the TV before sending.')}</HelperText>
      <View style={styles.actions}>
        <Button mode="outlined" icon="send" disabled={sending || !ready || !text} onPress={() => void send(false)} contentStyle={styles.button}>{t('Send')}</Button>
        <Button mode="contained" icon="keyboard-return" loading={sending} disabled={sending || !ready} onPress={() => void send(true)} contentStyle={styles.button}>{t('Send + Enter')}</Button>
      </View>
    </View>
  </Sheet>;
}
// Paper reserves 8dp above the native input; the outline starts at 6dp.
// A 2dp padding difference centers the line within the visible outline.
const styles = StyleSheet.create({ content: { paddingHorizontal: 24, gap: 12 }, input: { textAlignVertical: 'center', includeFontPadding: false, paddingTop: 10, paddingBottom: 12 }, actions: { flexDirection: 'row', gap: 12, justifyContent: 'flex-end', flexWrap: 'wrap' }, button: { minHeight: 48 } });
