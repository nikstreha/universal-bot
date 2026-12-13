import React, {useEffect, useRef, useState} from 'react';
import {ActivityIndicator, FlatList, Modal, Pressable, StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {storage} from '../composition';
import type {Collection, DateBucket, StoredFile} from '../domain/models';
import type {GridPalette} from './MediaGrid';

export type DateAction = 'jump' | 'folder';

export const dateLabel = (value: string) => new Date(value + 'T12:00:00').toLocaleDateString('ru-RU', {
  day: 'numeric', month: 'long', year: 'numeric',
});

export function CatalogDatePicker({mode, collection, query, kind, selected, color, onClose, onSelect}: {
  mode: DateAction;
  collection: Collection;
  query: string;
  kind?: StoredFile['media_kind'];
  selected: string;
  color: GridPalette;
  onClose: () => void;
  onSelect: (date: string) => void;
}) {
  const insets = useSafeAreaInsets();
  const [dates, setDates] = useState<DateBucket[]>([]);
  const [more, setMore] = useState(true);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const cursor = useRef<string | null>('');
  const pending = useRef(false);
  const live = useRef(true);

  async function load() {
    if (pending.current || cursor.current === null) return;
    pending.current = true;
    setLoading(true);
    setError('');
    try {
      const page = await storage.dates(collection, cursor.current, query, kind);
      if (!live.current) return;
      const next = page.next_cursor;
      if (next === cursor.current) throw new Error('Сервер вернул ту же страницу дат.');
      setDates(previous => [...previous, ...page.items]);
      cursor.current = next;
      setMore(next !== null);
    } catch (failure) {
      if (live.current) setError(failure instanceof Error ? failure.message : 'Не удалось загрузить даты.');
    } finally {
      pending.current = false;
      if (live.current) setLoading(false);
    }
  }

  useEffect(() => {
    live.current = true;
    void load();
    return () => {live.current = false;};
  }, []);

  const title = mode === 'jump' ? 'Перейти к дате' : 'Перейти к папке';
  return <Modal transparent statusBarTranslucent navigationBarTranslucent animationType="fade" onRequestClose={onClose}>
    <View style={[styles.overlay, {paddingTop: insets.top + 16, paddingBottom: insets.bottom + 16}]}>
      <Pressable accessible={false} onPress={onClose} style={StyleSheet.absoluteFill}/>
      <View style={[styles.panel, {backgroundColor: color.bg}]}>
        <View style={[styles.header, {borderColor: color.line}]}>
          <Text accessibilityRole="header" style={[styles.title, {color: color.ink}]}>{title}</Text>
          <Pressable accessibilityRole="button" accessibilityLabel="Закрыть" onPress={onClose} style={styles.close}>
            <Text style={[styles.cross, {color: color.muted}]}>×</Text>
          </Pressable>
        </View>
        <FlatList data={dates} keyExtractor={item => item.storage_date} style={styles.list}
          onEndReachedThreshold={0.45} onEndReached={() => {if (!error) void load();}}
          ListHeaderComponent={mode === 'folder' ? <Pressable accessibilityRole="button" accessibilityState={{selected: !selected}}
            onPress={() => onSelect('')} style={[styles.row, {borderColor: color.line}]}>
            <Text style={{color: !selected ? color.accent : color.ink, fontWeight: '600'}}>Весь архив</Text>
          </Pressable> : undefined}
          renderItem={({item}) => <Pressable accessibilityRole="button" accessibilityState={{selected: item.storage_date === selected}}
            onPress={() => onSelect(item.storage_date)} style={({pressed}) => [styles.row, {borderColor: color.line, backgroundColor: pressed ? color.surface : color.bg}]}>
            <Text style={{color: item.storage_date === selected ? color.accent : color.ink, flex: 1}}>{dateLabel(item.storage_date)}</Text>
            <Text style={{color: color.muted}}>{item.file_count.toLocaleString('ru-RU')}</Text>
          </Pressable>}
          ListEmptyComponent={!loading && !error ? <Text style={[styles.message, {color: color.muted}]}>Нет дат для выбранных файлов.</Text> : undefined}
          ListFooterComponent={loading ? <ActivityIndicator style={styles.message} color={color.accent}/> : error || more ?
            <Pressable accessibilityRole="button" onPress={() => void load()} style={styles.message}>
              <Text style={{color: color.accent, textAlign: 'center'}}>{error ? `${error} · Повторить` : 'Показать ещё даты'}</Text>
            </Pressable> : undefined}/>
      </View>
    </View>
  </Modal>;
}

const styles = StyleSheet.create({
  overlay: {flex: 1, justifyContent: 'center', paddingHorizontal: 16, backgroundColor: '#0007'},
  panel: {maxHeight: '100%', flexShrink: 1, borderRadius: 18, overflow: 'hidden'},
  header: {flexDirection: 'row', alignItems: 'center', paddingLeft: 18, paddingRight: 6, minHeight: 60, borderBottomWidth: StyleSheet.hairlineWidth},
  title: {fontSize: 20, fontWeight: '600', flex: 1},
  close: {width: 46, height: 46, alignItems: 'center', justifyContent: 'center'},
  cross: {fontSize: 28},
  list: {flexGrow: 0, flexShrink: 1},
  row: {minHeight: 49, paddingHorizontal: 18, flexDirection: 'row', alignItems: 'center', gap: 12, borderBottomWidth: StyleSheet.hairlineWidth},
  message: {padding: 16},
});
